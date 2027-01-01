// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package example.warehouse;

import dev.vertique.workflow.dsl.WorkflowStep;
import java.time.Duration;
import java.util.Map;

/** A warehouse library with no service dependency. */
public final class Cooling {
    private Cooling() {}

    public record Lot(boolean sealIntact) {}

    public static WorkflowStep<Lot> coolingHold(Duration hold, String release, String quarantine) {
        return c -> {
            c.exit("release", release);
            c.exit("quarantine", quarantine);
            c.timer("entry", hold, "check");
            c.decide(
                    "check",
                    lot -> lot.sealIntact() ? "ok" : "damaged",
                    Map.of("ok", "@release", "damaged", "@quarantine"));
        };
    }
}
