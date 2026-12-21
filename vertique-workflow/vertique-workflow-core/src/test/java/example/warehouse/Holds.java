// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package example.warehouse;

import dev.vertique.workflow.dsl.WorkflowStep;
import java.time.Duration;
import java.util.Map;

/** Warehouse library that routes a lot after cooling. */
public final class Holds {
    private Holds() {}

    /**
     * @param sealIntact whether the seal is intact
     */
    public record Lot(boolean sealIntact) {}

    /**
     * @param hold cooling time
     * @param release host step for an intact seal
     * @param quarantine host step for a damaged seal
     * @return the reusable hold
     */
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
