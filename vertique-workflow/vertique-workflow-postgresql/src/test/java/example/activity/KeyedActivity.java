// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package example.activity;

import dev.vertique.workflow.dsl.WorkflowStep;
import dev.vertique.workflow.dsl.WorkflowStepContext;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** Two deployed variants of the same keyed activity. */
public final class KeyedActivity {
    private KeyedActivity() {}

    public enum Status {
        CHECKPOINTED,
        REFUSED,
        UNCERTAIN,
        PENDING
    }

    public record Receipt(Status status, String reference) {
        public Receipt {
            Objects.requireNonNull(status);
            if (reference != null && !reference.matches("[A-Za-z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("Invalid reference");
            }
        }
    }

    public record CaseState(String key, long lookupAtSeconds, Receipt receipt, String ambiguity, String reducer) {}

    public static WorkflowStep<CaseState> ai(String invoke, String lookup, String read, String refused, String manual) {
        return activity(invoke, lookup, read, refused, manual, "v1");
    }

    public static WorkflowStep<CaseState> aiV2(
            String invoke, String lookup, String read, String refused, String manual) {
        return activity(invoke, lookup, read, refused, manual, "v2");
    }

    private static WorkflowStep<CaseState> activity(
            String invoke, String lookup, String read, String refused, String manual, String variant) {
        return c -> {
            c.exit("read", read);
            c.exit("refused", refused);
            c.exit("manual", manual);
            attempt(c, "entry", invoke, "inspect", "probe", variant);
            attempt(c, "probe", lookup, "checked", "pause", variant);
            c.timerAt("pause", s -> Instant.ofEpochSecond(s.lookupAtSeconds()), "last");
            attempt(c, "last", lookup, "finalStatus", "@manual", variant);
        };
    }

    private static void attempt(
            WorkflowStepContext<CaseState> c,
            String local,
            String service,
            String decision,
            String ambiguous,
            String variant) {
        String reducer = variant + "-" + local;
        c.call(
                local,
                service,
                CaseState::key,
                Receipt.class,
                (s, reply) -> new CaseState(s.key(), s.lookupAtSeconds(), reply, null, reducer),
                decision,
                (s, failure) -> new CaseState(
                        s.key(), s.lookupAtSeconds(), null, failure.reason().name(), reducer),
                ambiguous,
                Duration.ofHours(1),
                s -> new CaseState(s.key(), s.lookupAtSeconds(), null, "timeout", reducer),
                ambiguous);
        c.decide(
                decision,
                s -> s.receipt().status().name(),
                Map.of("CHECKPOINTED", "@read", "REFUSED", "@refused", "UNCERTAIN", "@manual", "PENDING", ambiguous));
    }
}
