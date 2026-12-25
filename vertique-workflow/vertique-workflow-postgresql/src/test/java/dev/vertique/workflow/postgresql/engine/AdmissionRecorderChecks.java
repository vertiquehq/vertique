// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import dev.vertique.inboxoutbox.DestinationType;
import dev.vertique.inboxoutbox.DispatchDeadline;
import dev.vertique.inboxoutbox.OutboxAdmission;
import dev.vertique.inboxoutbox.OutboxEntry;
import dev.vertique.inboxoutbox.OutboxService;
import dev.vertique.inboxoutbox.TransactionalMessageContext;
import dev.vertique.resilience.annotation.ResilienceAnnotations;
import dev.vertique.services.ResolvedServiceTarget;
import dev.vertique.services.ServiceTargetResolver;
import dev.vertique.services.dispatch.ServiceMethodDescriptor;
import dev.vertique.services.dispatch.ServiceMethodMeta;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamMeta;
import dev.vertique.services.dispatch.ServiceMethodMeta.ParamSource;
import dev.vertique.workflow.ops.WorkflowInstanceId;
import dev.vertique.workflow.services.recorder.OutboxSideEffectRecorder;
import dev.vertique.workflow.services.reply.ReplyHandle;
import dev.vertique.workflow.sideeffect.Admission;
import dev.vertique.workflow.sideeffect.DeadlineRecorder;
import dev.vertique.workflow.sideeffect.IntentKind;
import dev.vertique.workflow.sideeffect.RecorderResult;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectIntent;
import dev.vertique.workflow.sideeffect.WorkflowSideEffectIntent.Correlation;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.mockito.ArgumentCaptor;

/**
 * Checks that the service recorder writes an ordinary call and a bounded call as ordinary service rows, the bounded one
 * with its cutoff and reply budget as expiry, through one publish on the caller's transaction, and that it reports the
 * outbox's answer exactly as the outbox gave it. It runs the production recorder over a mocked outbox and resolver, so
 * it needs no database.
 */
final class AdmissionRecorderChecks {

    private static final String TARGET = "p7.recorder.call";
    private static final String OPERATION = "call";
    private static final Instant DEADLINE = Instant.parse("2031-04-05T06:07:08.123457Z");
    private static final Duration BUDGET = Duration.ofMillis(1500);
    private static final Map<String, String> ATTRIBUTION =
            Map.of("x-workflow-actor-kind", "USER", "x-workflow-actor-id", "u-7");

    private AdmissionRecorderChecks() {}

    /** The request of the operation. */
    record Request(String reference) {}

    /** The operation the intents address. */
    interface Contract {
        Future<String> call(Request request, DispatchDeadline deadline);
    }

    /** The recorder with the mocks it was built over. */
    private record Rig(
            OutboxService outbox, SqlClient tx, ServiceTargetResolver resolver, OutboxSideEffectRecorder recorder) {

        /** Guarded view of the recorder. */
        DeadlineRecorder<SqlClient> guarded() {
            return recorder;
        }
    }

    // --- Entry point ---

    /** Runs every recorder check. */
    static void checkRecorder() throws Exception {
        recorderOffersTheGuardedCapability();
        ordinaryCallWritesOneOrdinaryRow();
        guardedCallWritesOneExpiringRowWithTheSameContent();
        guardedOutcomeIsMappedWithoutRoundingOrAnotherClock();
        guardedFailureIsNeverElapsed();
        guardedCallRefusesTargetsThatAreNotReady();
        guardedCallAcceptsHandlerOnlyDeadlineParameter();
        guardedCallRefusesMissingOrLaterReply();
        guardedCallRefusesUnknownTargetAndBadHeaders();
        guardedCallNeverDowngradesToTheOrdinaryOutbox();
    }

    // --- Scenarios ---

    private static void recorderOffersTheGuardedCapability() throws Exception {
        Rig rig = rig(readyMeta());
        assertThat(rig.recorder()).as("one recorder serves both kinds of call").isInstanceOf(DeadlineRecorder.class);
        assertThat(rig.recorder().kind()).isEqualTo(IntentKind.SERVICE);
    }

    private static void ordinaryCallWritesOneOrdinaryRow() throws Exception {
        Rig rig = rig(plainMeta());
        when(rig.outbox().publish(same(rig.tx()), any(OutboxEntry.class)))
                .thenReturn(Future.succeededFuture(new OutboxAdmission.Admitted(7L, Instant.now(), null)));

        Future<RecorderResult> result = rig.recorder().record(intent(Map.of(), true, false), rig.tx());

        assertThat(result.succeeded()).as("ordinary call recorded").isTrue();
        OutboxEntry entry = entryOf(rig);
        verifyNoMoreInteractions(rig.outbox());
        assertThat(entry.destinationType()).isEqualTo(DestinationType.SERVICE);
        assertThat(entry.expiresAt()).as("an ordinary call has no expiry").isNull();
        assertThat(entry.timeToLive()).as("an ordinary call has no lifetime").isNull();
    }

    private static void guardedCallWritesOneExpiringRowWithTheSameContent() throws Exception {
        WorkflowSideEffectIntent intent = intent(headers(), true, false);
        Rig ordinary = rig(plainMeta());
        when(ordinary.outbox().publish(same(ordinary.tx()), any(OutboxEntry.class)))
                .thenReturn(Future.succeededFuture(new OutboxAdmission.Admitted(7L, Instant.now(), null)));
        assertThat(ordinary.recorder().record(intent, ordinary.tx()).succeeded())
                .isTrue();
        OutboxEntry plain = entryOf(ordinary);

        Rig rig = rig(readyMeta());
        Instant admitted = DEADLINE.minusSeconds(60);
        Instant expires = admitted.plus(BUDGET);
        admit(rig, new OutboxAdmission.Admitted(4242L, admitted, expires));

        var result = rig.guarded().recordBefore(intent, DEADLINE, BUDGET, rig.tx());

        assertThat(result.succeeded())
                .as("guarded call recorded: %s", result.cause())
                .isTrue();
        OutboxEntry entry = entryOf(rig);
        verifyNoMoreInteractions(rig.outbox());

        WorkflowInstanceId id = intent.correlation().workflowId();
        UUID wait = intent.correlation().reply().waitId();
        assertThat(entry.destinationType()).isEqualTo(DestinationType.SERVICE);
        assertThat(entry.expiresAt()).as("the cutoff is the expiry").isEqualTo(DEADLINE);
        assertThat(entry.timeToLive()).as("the reply budget is the lifetime").isEqualTo(BUDGET);
        assertThat(entry.destination()).isEqualTo(TARGET);
        assertThat(entry.eventType()).isEqualTo(OPERATION);
        assertThat(entry.aggregateType()).isEqualTo("WorkflowInstance");
        assertThat(entry.aggregateId()).isEqualTo(id.value().toString());
        assertThat(entry.payload()).isSameAs(intent.payload());
        assertThat(entry.scopeKey()).isEqualTo("tenant-7");
        assertThat(entry.headers())
                .containsAllEntriesOf(ATTRIBUTION)
                .containsEntry("x-workflow-id", id.value().toString())
                .containsEntry("x-workflow-step-sequence", "5")
                .containsEntry("x-workflow-definition-id", "p7-definition")
                .containsEntry("x-workflow-definition-scope", "acme")
                .containsEntry("x-workflow-scope", "tenant-7")
                .containsEntry("x-workflow-step-id", "probe");
        assertThat(entry.reply().handle()).isEqualTo(new ReplyHandle(id.value(), wait).encode());
        assertThat(entry.reply().completesLater()).isFalse();
        assertThat(entry.scheduledAt()).isNull();
        assertThat(entry.availableAt()).isNull();
        assertThat(entry.delayedJob()).isNull();
        assertThat(entry)
                .as("only the expiry and the lifetime differ from the ordinary entry")
                .usingRecursiveComparison()
                .ignoringFields("expiresAt", "timeToLive")
                .isEqualTo(plain);
    }

    private static void guardedOutcomeIsMappedWithoutRoundingOrAnotherClock() throws Exception {
        // A budget-capped admission, long before a deadline that is already past by the local clock.
        Instant past = Instant.parse("2001-01-01T00:00:00.000003Z");
        Instant admitted = Instant.parse("2000-12-31T23:59:58.000001Z");
        Instant budgeted = admitted.plus(BUDGET);
        mapped("budget-capped", past, new OutboxAdmission.Admitted(11L, admitted, budgeted));

        // A deadline-capped admission: the expiry is the deadline itself.
        Instant late = Instant.parse("2031-04-05T06:07:08.122001Z");
        mapped("deadline-capped", DEADLINE, new OutboxAdmission.Admitted(12L, late, DEADLINE));

        // An expired outcome, with a deadline that is far ahead by the local clock: the row exists and is named.
        Instant far = Instant.parse("9999-12-31T23:59:59.999999Z");
        Instant checkedAt = Instant.parse("2031-04-05T06:07:08.000009Z");
        Instant reached = Instant.parse("2031-04-05T06:07:08.000004Z");
        Rig elapsed = rig(readyMeta());
        admit(elapsed, new OutboxAdmission.Expired(13L, checkedAt, reached));
        var none = elapsed.guarded().recordBefore(intent(headers(), true, false), far, BUDGET, elapsed.tx());
        assertThat(none.succeeded())
                .as("elapsed is a success: %s", none.cause())
                .isTrue();
        assertThat(none.result())
                .as("the expired write is reported as its own result, with its row, its sample and its expiry")
                .isEqualTo(new Admission.Elapsed(13L, checkedAt, reached));
        assertThat(entryOf(elapsed).expiresAt()).isEqualTo(far);
        verifyNoMoreInteractions(elapsed.outbox());
    }

    private static void mapped(String label, Instant deadline, OutboxAdmission.Admitted write) throws Exception {
        Rig rig = rig(readyMeta());
        admit(rig, write);
        var admission = rig.guarded().recordBefore(intent(headers(), true, false), deadline, BUDGET, rig.tx());
        assertThat(admission.succeeded())
                .as("%s recorded as the outbox admitted it: %s", label, admission.cause())
                .isTrue();
        assertThat(admission.result()).as(label).isInstanceOf(Admission.Admitted.class);
        Admission.Admitted admitted = (Admission.Admitted) admission.result();
        assertThat(admitted.entryId()).as(label).isEqualTo(write.entryId());
        assertThat(admitted.admittedAt()).as(label).isEqualTo(write.admittedAt());
        assertThat(admitted.expiresAt()).as(label).isEqualTo(write.expiresAt());
        OutboxEntry entry = entryOf(rig);
        assertThat(entry.destinationType()).as(label).isEqualTo(DestinationType.SERVICE);
        assertThat(entry.expiresAt()).as(label).isEqualTo(deadline);
        assertThat(entry.timeToLive()).as(label).isEqualTo(BUDGET);
        verifyNoMoreInteractions(rig.outbox());
    }

    private static void guardedFailureIsNeverElapsed() throws Exception {
        Rig rig = rig(readyMeta());
        IllegalStateException failure = new IllegalStateException("clock unavailable");
        when(rig.outbox().publish(same(rig.tx()), any(OutboxEntry.class))).thenReturn(Future.failedFuture(failure));

        var result = rig.guarded().recordBefore(intent(headers(), true, false), DEADLINE, BUDGET, rig.tx());

        assertThat(result.failed()).as("a write failure fails the recording").isTrue();
        assertThat(result.cause()).isSameAs(failure);
        assertThat(entryOf(rig).destinationType()).isEqualTo(DestinationType.SERVICE);
        verifyNoMoreInteractions(rig.outbox());
    }

    private static void guardedCallRefusesTargetsThatAreNotReady() throws Exception {
        ParamMeta payload = payloadParam();
        ParamMeta deadline = deadlineParam();
        ParamMeta context = new ParamMeta(
                "context",
                ParamSource.DISPATCH_CONTEXT,
                TransactionalMessageContext.class,
                TransactionalMessageContext.class.getName());
        Map<String, ServiceMethodMeta> refused = new LinkedHashMap<>();
        refused.put("no deadline parameter", meta(false, List.of(payload), List.of(payload)));
        refused.put("message context only", meta(false, List.of(payload, context), List.of(payload, context)));
        refused.put("two deadline parameters", meta(false, List.of(payload), List.of(payload, deadline, deadline)));
        refused.put(
                "contract declares it, handler does not", meta(false, List.of(payload, deadline), List.of(payload)));
        refused.put("one-way", meta(true, List.of(payload, deadline), List.of(payload, deadline)));
        refused.put(
                "two payload parameters",
                meta(false, List.of(payload, payload, deadline), List.of(payload, payload, deadline)));
        for (Map.Entry<String, ServiceMethodMeta> candidate : refused.entrySet()) {
            Rig rig = rig(candidate.getValue());
            var result = rig.guarded().recordBefore(intent(headers(), true, false), DEADLINE, BUDGET, rig.tx());
            assertThat(result.failed()).as("refused: %s", candidate.getKey()).isTrue();
            assertThat(result.cause()).as(candidate.getKey()).isInstanceOf(IllegalStateException.class);
            assertThat(String.valueOf(result.cause().getMessage()))
                    .as(candidate.getKey())
                    .doesNotContain("P7-recorder");
            assertCarriesNoTargetOrPayload(candidate.getKey(), result.cause());
            verifyNoInteractions(rig.outbox());
        }
    }

    private static void guardedCallAcceptsHandlerOnlyDeadlineParameter() throws Exception {
        ServiceMethodMeta split = meta(false, List.of(payloadParam()), List.of(payloadParam(), deadlineParam()));
        Rig rig = rig(split);
        admit(rig, new OutboxAdmission.Admitted(9L, DEADLINE.minusMillis(1), DEADLINE));

        var result = rig.guarded().recordBefore(intent(headers(), true, false), DEADLINE, BUDGET, rig.tx());

        assertThat(result.succeeded())
                .as("ready by the actual handler: %s", result.cause())
                .isTrue();
        assertThat(entryOf(rig).destinationType()).isEqualTo(DestinationType.SERVICE);
    }

    private static void guardedCallRefusesMissingOrLaterReply() throws Exception {
        Rig none = rig(readyVoidMeta());
        var withoutReply = none.guarded().recordBefore(intent(headers(), false, false), DEADLINE, BUDGET, none.tx());
        assertThat(withoutReply.failed()).as("a bounded call needs a reply").isTrue();
        assertCarriesNoTargetOrPayload("no reply wait", withoutReply.cause());
        verifyNoInteractions(none.outbox());

        Rig later = rig(readyVoidMeta());
        var completesLater = later.guarded().recordBefore(intent(headers(), true, true), DEADLINE, BUDGET, later.tx());
        assertThat(completesLater.failed())
                .as("a bounded call needs an immediate reply")
                .isTrue();
        assertCarriesNoTargetOrPayload("reply completes later", completesLater.cause());
        verifyNoInteractions(later.outbox());
    }

    private static void guardedCallRefusesUnknownTargetAndBadHeaders() throws Exception {
        Rig unknown = rig(readyMeta());
        when(unknown.resolver().resolve("p7.recorder.unknown")).thenThrow(new IllegalArgumentException("unknown"));
        WorkflowSideEffectIntent stray = intent("p7.recorder.unknown", headers(), true, false);
        var missing = unknown.guarded().recordBefore(stray, DEADLINE, BUDGET, unknown.tx());
        assertThat(missing.failed()).isTrue();
        assertThat(missing.cause()).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(unknown.outbox());

        Rig bad = rig(readyMeta());
        Map<String, String> nullValue = new HashMap<>();
        nullValue.put("x-app-secret-name", null);
        var invalid = bad.guarded().recordBefore(intent(nullValue, true, false), DEADLINE, BUDGET, bad.tx());
        assertThat(invalid.failed()).isTrue();
        assertThat(invalid.cause()).isInstanceOf(IllegalArgumentException.class);
        assertThat(invalid.cause().getMessage()).contains("x-app-secret-name");
        verifyNoInteractions(bad.outbox());
    }

    private static void guardedCallNeverDowngradesToTheOrdinaryOutbox() throws Exception {
        // A repository or decorator that ignores the expiry answers an expiring write without one
        Rig ignoring = rig(readyMeta());
        admit(ignoring, new OutboxAdmission.Admitted(1L, Instant.now(), null));

        var admitted = ignoring.guarded().recordBefore(intent(headers(), true, false), DEADLINE, BUDGET, ignoring.tx());

        assertThat(admitted.failed())
                .as("an outbox answer without an expiry is no admission")
                .isTrue();
        assertThat(admitted.result()).as("no admission is returned").isNull();
        assertCarriesNoTargetOrPayload("answer without an expiry", admitted.cause());
        assertThat(entryOf(ignoring).expiresAt())
                .as("the write asked for the expiry")
                .isEqualTo(DEADLINE);

        Rig expired = rig(readyMeta());
        admit(expired, new OutboxAdmission.Expired(2L, Instant.now(), null));

        var settled = expired.guarded().recordBefore(intent(headers(), true, false), DEADLINE, BUDGET, expired.tx());

        assertThat(settled.failed())
                .as("an expired answer without an expiry is no elapsed result")
                .isTrue();
        assertThat(settled.result()).as("no admission is returned").isNull();
        assertCarriesNoTargetOrPayload("expired answer without an expiry", settled.cause());

        // A header cannot select another route for an ordinary call
        Rig forged = rig(readyMeta());
        when(forged.outbox().publish(same(forged.tx()), any(OutboxEntry.class)))
                .thenReturn(Future.succeededFuture(new OutboxAdmission.Admitted(1L, Instant.now(), null)));
        Map<String, String> routed = Map.of("x-destination-type", DestinationType.KAFKA.id());
        assertThat(forged.recorder()
                        .record(intent(routed, true, false), forged.tx())
                        .succeeded())
                .isTrue();
        assertThat(entryOf(forged).destinationType())
                .as("a header cannot select the route")
                .isEqualTo(DestinationType.SERVICE);
    }

    // --- Helpers ---

    /** A refusal of the bounded shape names neither the configured target nor the payload, in any cause. */
    private static void assertCarriesNoTargetOrPayload(String label, Throwable refusal) {
        assertThat(refusal).as("%s: a refusal", label).isNotNull();
        for (Throwable cause = refusal; cause != null; cause = cause.getCause()) {
            assertThat(String.valueOf(cause.getMessage()))
                    .as("%s: message of %s", label, cause.getClass().getSimpleName())
                    .doesNotContain(TARGET)
                    .doesNotContain("services/p7/recorder/" + OPERATION)
                    .doesNotContain("P7-recorder");
        }
    }

    private static Rig rig(ServiceMethodMeta meta) {
        OutboxService outbox = mock(OutboxService.class);
        ServiceTargetResolver resolver = resolverOf(meta);
        return new Rig(outbox, mock(SqlClient.class), resolver, new OutboxSideEffectRecorder(outbox, resolver));
    }

    private static ServiceTargetResolver resolverOf(ServiceMethodMeta meta) {
        ServiceTargetResolver resolver = mock(ServiceTargetResolver.class);
        when(resolver.resolve(TARGET))
                .thenReturn(new ResolvedServiceTarget(
                        TARGET, Contract.class, "p7", "recorder", OPERATION, meta, meta.address()));
        return resolver;
    }

    private static void admit(Rig rig, OutboxAdmission answer) {
        when(rig.outbox().publish(same(rig.tx()), any(OutboxEntry.class))).thenReturn(Future.succeededFuture(answer));
    }

    /** The entry of the one publish the recorder made on the transaction. */
    private static OutboxEntry entryOf(Rig rig) {
        ArgumentCaptor<OutboxEntry> captor = ArgumentCaptor.forClass(OutboxEntry.class);
        verify(rig.outbox()).publish(same(rig.tx()), captor.capture());
        return captor.getValue();
    }

    private static Map<String, String> headers() {
        Map<String, String> headers = new HashMap<>(ATTRIBUTION);
        headers.put("x-workflow-scope", "intruder");
        return headers;
    }

    private static WorkflowSideEffectIntent intent(Map<String, String> headers, boolean reply, boolean completesLater) {
        return intent(TARGET, headers, reply, completesLater);
    }

    private static WorkflowSideEffectIntent intent(
            String target, Map<String, String> headers, boolean reply, boolean completesLater) {
        Correlation.Reply replyWait = reply ? new Correlation.Reply(UUID.randomUUID(), completesLater) : null;
        Correlation correlation = new Correlation(
                new WorkflowInstanceId(UUID.randomUUID()),
                5L,
                "p7-definition",
                "acme",
                "tenant-7",
                "probe",
                null,
                null,
                null,
                replyWait);
        return new WorkflowSideEffectIntent(
                IntentKind.SERVICE, target, new Request("P7-recorder"), headers, correlation);
    }

    private static ParamMeta payloadParam() {
        return new ParamMeta("request", ParamSource.PAYLOAD, Request.class);
    }

    private static ParamMeta deadlineParam() {
        return new ParamMeta(
                "deadline", ParamSource.DISPATCH_CONTEXT, DispatchDeadline.class, DispatchDeadline.class.getName());
    }

    private static ServiceMethodMeta readyMeta() throws NoSuchMethodException {
        return meta(false, List.of(payloadParam(), deadlineParam()), List.of(payloadParam(), deadlineParam()));
    }

    /** A ready target that returns {@code Void}, so that only the missing reply can refuse the call. */
    private static ServiceMethodMeta readyVoidMeta() throws NoSuchMethodException {
        List<ParamMeta> params = List.of(payloadParam(), deadlineParam());
        return meta(false, Void.class, params, params);
    }

    private static ServiceMethodMeta plainMeta() throws NoSuchMethodException {
        return meta(false, List.of(payloadParam()), List.of(payloadParam()));
    }

    private static ServiceMethodMeta meta(boolean oneWay, List<ParamMeta> contract, List<ParamMeta> handler)
            throws NoSuchMethodException {
        return meta(oneWay, String.class, contract, handler);
    }

    private static ServiceMethodMeta meta(
            boolean oneWay, Class<?> returnType, List<ParamMeta> contract, List<ParamMeta> handler)
            throws NoSuchMethodException {
        ServiceMethodDescriptor descriptor =
                ServiceMethodDescriptor.of(Contract.class.getMethod(OPERATION, Request.class, DispatchDeadline.class));
        return new ServiceMethodMeta(
                new Object(),
                descriptor,
                descriptor,
                "services/p7/recorder/" + OPERATION,
                TARGET,
                "p7",
                "recorder",
                OPERATION,
                Request.class,
                returnType,
                contract,
                handler,
                ResilienceAnnotations.NONE,
                List.of(),
                List.of(),
                oneWay);
    }
}
