// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.vertique.job.operations.JobRetryTarget;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Verifies which stored executions {@link JobReplayPolicy} admits for an operator retry: the exact
 * handler and queue opt-in, the size flag, and the fail-closed structural check of the stored
 * context carrier.
 */
class JobReplayPolicyTest {

    private static final String HANDLER = "job.delayed.mail";
    private static final String QUEUE = "mail";
    private static final String SCOPE = "eu";
    private static final Set<JobRetryTarget> TARGETS = Set.of(new JobRetryTarget(HANDLER, QUEUE));

    private static boolean eligible(String metadataJson) {
        return JobReplayPolicy.eligible(TARGETS, HANDLER, QUEUE, SCOPE, metadataJson, false);
    }

    @Test
    @DisplayName("an absent carrier is empty context and qualifies")
    void absentCarrier() {
        assertTrue(eligible(null));
    }

    @ParameterizedTest(name = "admits {0}")
    @ValueSource(
            strings = {
                "{\"context\": {}}",
                "{\"context\": {\"correlation\": {\"id\": \"c-1\"}}}",
                "{\"context\": {\"localization\": {\"locale\": \"fi\"}}}",
                "{\"context\": {\"scope\": {\"scopeKey\": \"eu\"}}}",
                "{\"context\": {\"correlation\": {\"future\": [1, {\"a\": true}]}, \"localization\": {},"
                        + " \"scope\": {\"scopeKey\": \"eu\"}}}"
            })
    void admitsAllowedCarriers(String metadata) {
        assertTrue(eligible(metadata));
    }

    @ParameterizedTest(name = "refuses {0}")
    @ValueSource(
            strings = {
                "",
                "null",
                "true",
                "42",
                "\"text\"",
                "[]",
                "{}",
                "{not json",
                "{\"other\": {}}",
                "{\"context\": {}, \"other\": {}}",
                "{\"context\": null}",
                "{\"context\": []}",
                "{\"context\": \"text\"}",
                "{\"context\": {\"identity-snapshot\": {\"sig\": \"x\"}}}",
                "{\"context\": {\"correlation\": {}, \"identity-snapshot\": {}}}",
                "{\"context\": {\"tenant\": {}}}",
                "{\"context\": {\"correlation\": \"c-1\"}}",
                "{\"context\": {\"localization\": null}}",
                "{\"context\": {\"scope\": {}}}",
                "{\"context\": {\"scope\": {\"scopeKey\": \"us\"}}}",
                "{\"context\": {\"scope\": {\"scopeKey\": \"EU\"}}}",
                "{\"context\": {\"scope\": {\"scopeKey\": 7}}}",
                "{\"context\": {\"scope\": {\"scopeKey\": null}}}",
                "{\"context\": {\"scope\": {\"scopeKey\": \"eu\", \"extra\": 1}}}",
                "{\"context\": {\"scope\": {\"other\": \"eu\"}}}"
            })
    void refusesOtherCarriers(String metadata) {
        assertFalse(eligible(metadata));
    }

    @Test
    @DisplayName("a namespace body nested beyond the durable depth bound is refused")
    void refusesExcessiveDepth() {
        String body = "{\"a\": ".repeat(40) + "1" + "}".repeat(40);
        assertFalse(eligible("{\"context\": {\"correlation\": " + body + "}}"));
    }

    @Test
    @DisplayName("carrier text over the byte limit is refused even when the caller did not flag it")
    void refusesUnflaggedOversizedText() {
        String text = "{\"context\": {}}" + " ".repeat(262_144);
        assertFalse(eligible(text));
    }

    @Test
    @DisplayName("the byte limit counts UTF-8 bytes rather than characters")
    void countsUtf8Bytes() {
        String text = "{\"context\": {\"correlation\": {\"v\": \"" + "€".repeat(90_000) + "\"}}}";
        assertTrue(text.length() < 262_144);
        assertFalse(eligible(text));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "{\"context\": {}}")
    @DisplayName("the oversized flag refuses whatever text came with it")
    void oversizedFlagRefuses(String metadata) {
        assertFalse(JobReplayPolicy.eligible(TARGETS, HANDLER, QUEUE, SCOPE, metadata, true));
    }

    @Test
    @DisplayName("no contributed target admits nothing")
    void emptyTargets() {
        assertFalse(JobReplayPolicy.eligible(Set.of(), HANDLER, QUEUE, SCOPE, null, false));
    }

    @Test
    @DisplayName("handler and queue must both match exactly")
    void exactPair() {
        assertFalse(JobReplayPolicy.eligible(TARGETS, HANDLER, "other", SCOPE, null, false));
        assertFalse(JobReplayPolicy.eligible(TARGETS, "job.delayed.other", QUEUE, SCOPE, null, false));
        assertFalse(JobReplayPolicy.eligible(TARGETS, HANDLER, "MAIL", SCOPE, null, false));
    }
}
