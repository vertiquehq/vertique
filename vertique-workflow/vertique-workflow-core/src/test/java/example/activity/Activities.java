// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package example.activity;

import dev.vertique.workflow.dsl.WorkflowStep;
import dev.vertique.workflow.dsl.WorkflowStepContext;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** A keyed invocation with two bounded read-only lookups. */
public final class Activities {
    private Activities() {}

    /** Validated service outcomes. */
    public enum Status {
        /** A result is ready to read. */
        CHECKPOINTED,
        /** The operation was refused. */
        REFUSED,
        /** The outcome needs manual reconciliation. */
        UNCERTAIN,
        /** A lookup may resolve the operation. */
        PENDING
    }

    /**
     * @param status service outcome
     * @param reference optional opaque result reference
     */
    public record Receipt(Status status, String reference) {
        public Receipt {
            Objects.requireNonNull(status);
            if (reference != null && !reference.matches("[A-Za-z0-9_-]{1,64}")) {
                throw new IllegalArgumentException("Invalid reference");
            }
        }
    }

    /**
     * @param key occurrence key assigned by the host
     * @param lookupAt instant of the final lookup
     * @param receipt latest confirmed response, if any
     * @param ambiguity reason for an inconclusive attempt, if any
     */
    public record CaseState(String key, Instant lookupAt, Receipt receipt, String ambiguity) {
        private CaseState received(Receipt reply) {
            return new CaseState(key, lookupAt, reply, null);
        }

        private CaseState ambiguous(String reason) {
            return new CaseState(key, lookupAt, null, reason);
        }
    }

    /**
     * @param invoke service accepting the keyed operation
     * @param lookup read-only service
     * @param read authorized read step
     * @param refused refusal step
     * @param manual reconciliation step
     * @return the reusable activity
     */
    public static WorkflowStep<CaseState> ai(String invoke, String lookup, String read, String refused, String manual) {
        return c -> {
            c.exit("read", read);
            c.exit("refused", refused);
            c.exit("manual", manual);
            attempt(c, "entry", invoke, "inspect", "probe");
            inspect(c, "inspect", "probe");
            attempt(c, "probe", lookup, "checked", "pause");
            inspect(c, "checked", "pause");
            c.timerAt("pause", CaseState::lookupAt, "last");
            attempt(c, "last", lookup, "finalStatus", "@manual");
            inspect(c, "finalStatus", "@manual");
        };
    }

    private static void attempt(
            WorkflowStepContext<CaseState> c, String local, String service, String success, String ambiguous) {
        c.call(
                local,
                service,
                CaseState::key,
                Receipt.class,
                CaseState::received,
                success,
                (s, failure) -> s.ambiguous(failure.reason().name()),
                ambiguous,
                Duration.ofSeconds(30),
                s -> s.ambiguous("timeout"),
                ambiguous);
    }

    private static void inspect(WorkflowStepContext<CaseState> c, String local, String pending) {
        c.decide(
                local,
                s -> s.receipt().status().name(),
                Map.of("CHECKPOINTED", "@read", "REFUSED", "@refused", "UNCERTAIN", "@manual", "PENDING", pending));
    }
}
