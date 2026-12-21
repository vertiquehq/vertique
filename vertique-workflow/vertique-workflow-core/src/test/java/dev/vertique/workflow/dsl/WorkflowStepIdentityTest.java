// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.dsl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.workflow.dsl.WorkflowStepTest.Definition;
import dev.vertique.workflow.plan.WaitSignalNode;
import dev.vertique.workflow.plan.WorkflowPlan;
import dev.vertique.workflow.registry.DefaultWorkflowRegistry;
import dev.vertique.workflow.registry.store.WorkflowScopes;
import example.activity.Activities.CaseState;
import example.activity.Activities.Receipt;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Checks durable plan identity across independent compilations and one-change variants. */
class WorkflowStepIdentityTest {
    // SHA-256 of the unframed domain followed by length-prefixed UTF-8 fields OK, päck, bad, review.
    // Their big-endian four-byte lengths are 2, 5, 3 and 6.
    private static final String RESOLVER =
            "check.inspect.resolver.v1.24c97e6006cfae1343decc9e505ea1bd685711a85a848dd90c12dbe27c373179";

    @Test
    @DisplayName("Reversing route insertion order across fresh JVMs retains nodes, callback ids and hash")
    void rebuildInFreshJvms(@TempDir Path temp) throws Exception {
        String forward = snapshot(temp, false);
        String reversed = snapshot(temp, true);
        assertEquals(forward, reversed);
        assertTrue(forward.contains(RESOLVER), forward);
    }

    private static String snapshot(Path temp, boolean reverse) throws Exception {
        Path result = temp.resolve(reverse ? "reverse" : "forward");
        Path log = temp.resolve(result.getFileName() + ".log");
        Process child = new ProcessBuilder(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp",
                        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                        WorkflowStepIdentityTest.class.getName(),
                        result.toString(),
                        Boolean.toString(reverse))
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .redirectInput(ProcessBuilder.Redirect.INHERIT)
                .start();
        try {
            assertTrue(child.waitFor(20, TimeUnit.SECONDS), "Child JVM did not finish");
            assertEquals(0, child.exitValue(), Files.readString(log));
            return Files.readString(result);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue(child.waitFor(5, TimeUnit.SECONDS), "Child JVM did not stop");
            }
        }
    }

    /**
     * Compiles the same bound definition in each child process.
     * @param args output file and whether to reverse the route order
     * @throws IOException if the snapshot cannot be written
     */
    public static void main(String[] args) throws IOException {
        var definition = activity(Boolean.parseBoolean(args[1]) ? Variant.REVERSED : Variant.BASE);
        var plan = bound(definition, "receipt-v1");
        Files.writeString(Path.of(args[0]), plan.nodes() + "\n" + plan.planHash());
    }

    @Test
    @DisplayName("Only structural activity changes move the registered plan hash")
    void detectRouteDrift() {
        var baseline = activity(Variant.BASE);
        String hash = baseline.register().plan().planHash();
        for (Variant variant : new Variant[] {Variant.ROUTES, Variant.TARGET, Variant.TIMEOUT, Variant.FAILURE}) {
            assertNotEquals(hash, activity(variant).register().plan().planHash(), variant.name());
        }
        var renamed = bound(baseline, "receipt-v2");
        assertEquals(
                "receipt-v2",
                assertInstanceOf(WaitSignalNode.class, renamed.nodes().get(1)).payloadTypeName());
        assertNotEquals(hash, renamed.planHash());
        assertEquals(hash, activity(Variant.BODY).register().plan().planHash());
    }

    private static WorkflowPlan bound(Definition<CaseState> definition, String replyName) {
        return new DefaultWorkflowRegistry()
                .build(WorkflowScopes.DEFAULT, definition, Map.of(Receipt.class.getName(), replyName))
                .plan();
    }

    private enum Variant {
        BASE,
        REVERSED,
        ROUTES,
        TARGET,
        TIMEOUT,
        FAILURE,
        BODY
    }

    private static Definition<CaseState> activity(Variant variant) {
        return new Definition<>(CaseState.class, wf -> wf.step("check", c -> {
                    c.exit("ready", "päck");
                    c.exit("manual", "review");
                    c.call(
                            "entry",
                            variant == Variant.TARGET ? "lookup" : "invoke",
                            CaseState::key,
                            Receipt.class,
                            (s, r) -> s,
                            "inspect",
                            (s, f) -> s,
                            variant == Variant.FAILURE ? "@ready" : "@manual",
                            Duration.ofSeconds(variant == Variant.TIMEOUT ? 11 : 10),
                            s -> s,
                            "@manual");
                    var routes = new LinkedHashMap<String, String>();
                    routes.put("OK", variant == Variant.ROUTES ? "@manual" : "@ready");
                    routes.put("bad", variant == Variant.ROUTES ? "@ready" : "@manual");
                    c.decide(
                            "inspect",
                            variant == Variant.BODY ? s -> "bad" : s -> "OK",
                            variant == Variant.REVERSED ? routes.reversed() : routes);
                })
                .complete("päck")
                .complete("review"));
    }
}
