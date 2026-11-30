// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import static dev.vertique.mcp.server.McpRequestDispatcher.AUTHORIZATION_KEY;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import dagger.BindsInstance;
import dagger.Component;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.ElementsIntoSet;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.core.context.ContextValue;
import dev.vertique.core.exception.TooManyRequestsException;
import dev.vertique.core.extension.ExtensionPhase;
import dev.vertique.core.failure.ContextAwareFailureTranslator;
import dev.vertique.core.failure.FailureTranslator;
import dev.vertique.correlation.CorrelationContextFactory;
import dev.vertique.mcp.lifecycle.McpErrorType;
import dev.vertique.mcp.lifecycle.McpOutcome;
import dev.vertique.mcp.lifecycle.McpRequestCompletedEvent;
import dev.vertique.mcp.lifecycle.McpRequestLifecycleObserver;
import dev.vertique.mcp.lifecycle.McpRequestObservation;
import dev.vertique.mcp.lifecycle.McpRequestTerminalEvent;
import dev.vertique.mcp.lifecycle.McpRequestTerminalObservation;
import dev.vertique.mcp.lifecycle.McpResultType;
import dev.vertique.mcp.tool.McpAccessMode;
import dev.vertique.mcp.tool.McpCancellationSignal;
import dev.vertique.mcp.tool.McpContent;
import dev.vertique.mcp.tool.McpExceptionMapper;
import dev.vertique.mcp.tool.McpExceptionMapperCustomizer;
import dev.vertique.mcp.tool.McpInputRejectionException;
import dev.vertique.mcp.tool.McpPreparedToolCall;
import dev.vertique.mcp.tool.McpToolAccess;
import dev.vertique.mcp.tool.McpToolAnnotations;
import dev.vertique.mcp.tool.McpToolDescriptor;
import dev.vertique.mcp.tool.McpToolErrorException;
import dev.vertique.mcp.tool.McpToolInvoker;
import dev.vertique.mcp.tool.McpToolResult;
import dev.vertique.rest.core.config.HttpConfig;
import dev.vertique.rest.core.middleware.RequestContextLifecycle;
import dev.vertique.rest.core.security.SecurityRuntime;
import dev.vertique.rest.security.DefaultSecurityClaimMapper;
import dev.vertique.rest.security.IdentityResolutionMiddleware;
import dev.vertique.security.SecurityContext;
import dev.vertique.security.SecurityIdentity;
import dev.vertique.security.authz.AuthorizationDecision;
import dev.vertique.security.resolver.SecurityIdentityResolutionContext;
import dev.vertique.security.resolver.SecurityIdentityResolver;
import dev.vertique.security.runtime.events.SecurityEventEmitter;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.RequestBody;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Nullable;
import jakarta.inject.Singleton;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;

/**
 * Proves how a failed tool invocation is translated through {@link McpExceptionMapper} and answered, at the router.
 *
 * <p>Each case composes the dispatcher from a test Dagger graph that includes the production {@link McpServerModule},
 * with the scenario's {@link McpExceptionMapperCustomizer customizers}, tools and lifecycle observer contributed
 * into its sets. So the customizer ordering, the once-at-startup assembly and the startup failure of a throwing
 * customizer are the module's own behavior, not this test's. The composed dispatcher is mounted behind the real
 * router and HTTP server, and every case asserts the HTTP status, the response headers, the JSON-RPC body and the
 * terminal tuple (outcome, error type, result type, status, JSON-RPC code). Answers that must equal a
 * handler-returned result are compared byte for byte with a twin call whose handler returns that result.
 *
 * <p>The settling cases drive the same composed dispatcher against a mocked routing context, because the only way
 * to make settling a result throw is to fail one read of the request's authorization summary while the terminal
 * event is built.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class McpToolFailureTranslationTest {

    private static final String PROTOCOL_VERSION = "2026-07-28";
    private static final String TOOL = "failure-translation-fixture";
    private static final String REQUEST_PATH = "/mcp/";
    private static final int INTERNAL_ERROR_CODE = -32603;
    private static final int RATE_LIMIT_CODE = -32010;
    private static final String OBJECT_SCHEMA = "{\"type\":\"object\"}";
    private static final String NAME_OUTPUT_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"name\":{\"type\":\"string\"}},\"required\":[\"name\"]}";
    private static final String COUNT_INPUT_SCHEMA =
            "{\"type\":\"object\",\"properties\":{\"count\":{\"type\":\"integer\"}},\"required\":[\"count\"]}";

    /** The response headers of every SSE answer of a {@code tools/call}, in order. */
    private static final List<Map.Entry<String, String>> SSE_HEADERS = List.of(
            Map.entry("content-type", "text/event-stream"),
            Map.entry("X-Accel-Buffering", "no"),
            Map.entry("transfer-encoding", "chunked"));

    private static final Terminal TOOL_ERROR =
            new Terminal(McpOutcome.TOOL_ERROR, McpErrorType.HANDLER, McpResultType.COMPLETE, 200, null);
    private static final Terminal INTERNAL =
            new Terminal(McpOutcome.FAILED, McpErrorType.INTERNAL, McpResultType.NONE, 500, INTERNAL_ERROR_CODE);
    private static final Terminal SERIALIZATION =
            new Terminal(McpOutcome.FAILED, McpErrorType.SERIALIZATION, McpResultType.NONE, 500, INTERNAL_ERROR_CODE);
    private static final Terminal OUTPUT_VALIDATION = new Terminal(
            McpOutcome.FAILED, McpErrorType.OUTPUT_VALIDATION, McpResultType.NONE, 500, INTERNAL_ERROR_CODE);
    private static final Terminal RATE_LIMITED =
            new Terminal(McpOutcome.REJECTED, McpErrorType.RATE_LIMIT, McpResultType.NONE, 429, RATE_LIMIT_CODE);

    private Vertx vertx;
    private final List<HttpServer> servers = new ArrayList<>();
    private final List<HttpClient> clients = new ArrayList<>();

    @BeforeEach
    void startVertx() {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void stopVertx() throws Exception {
        List<Future<Void>> closing = new ArrayList<>();
        clients.forEach(client -> closing.add(client.close()));
        servers.forEach(server -> closing.add(server.close()));
        await(Future.join(closing));
        await(vertx.close());
    }

    @Nested
    @DisplayName("translation of a failed invocation")
    class Translation {

        @Test
        @DisplayName("a handler exception translated to McpToolErrorException answers a text-only tool error")
        void shouldAnswerToolErrorForSynchronousHandlerException() throws Exception {
            Exchange translated = call(scenario(
                    ScriptedTool.throwing(new IllegalStateException("secret sku 77")),
                    customizer(mapper ->
                            mapper.on(IllegalStateException.class, e -> new McpToolErrorException("Out of stock")))));

            assertTextToolError(translated, "Out of stock");
            assertThat(new String(translated.body(), UTF_8)).doesNotContain("secret sku 77");
            assertSameAnswer(translated, call(scenario(ScriptedTool.returning(McpToolResult.error("Out of stock")))));
        }

        @Test
        @DisplayName("a synchronously thrown AssertionError is translated like a failed future")
        void shouldTranslateASynchronouslyThrownAssertionError() throws Exception {
            // Given a handler whose invoke() throws an Error that is not a VirtualMachineError, and a translator for it
            // When it is called (the call fails if no answer arrives within the fixture's bound)
            Exchange translated = call(scenario(
                    ScriptedTool.throwing(new AssertionError("secret sku 77")),
                    customizer(mapper -> mapper.on(AssertionError.class, e -> new McpToolErrorException("Failed")))));

            // Then the answer is the translated tool error with one HANDLER terminal, and the detail stays out
            assertTextToolError(translated, "Failed");
            assertThat(new String(translated.body(), UTF_8)).doesNotContain("secret sku 77");
            assertSameAnswer(translated, call(scenario(ScriptedTool.returning(McpToolResult.error("Failed")))));
        }

        @Test
        @DisplayName("a synchronously thrown checked exception is translated like a failed future")
        void shouldTranslateASynchronouslyThrownCheckedException() throws Exception {
            // Given a handler whose invoke() throws a checked IOException, and a translator for Throwable
            // When it is called
            Exchange translated = call(scenario(
                    ScriptedTool.throwing(new java.io.IOException("secret sku 77")),
                    customizer(mapper -> mapper.on(Throwable.class, e -> new McpToolErrorException("Failed")))));

            // Then the answer is the translated tool error
            assertTextToolError(translated, "Failed");
            assertThat(new String(translated.body(), UTF_8)).doesNotContain("secret sku 77");
        }

        @Test
        @DisplayName("a synchronously thrown InternalError answers the internal error without translation")
        void shouldAnswerInternalErrorForASynchronouslyThrownVirtualMachineError() throws Exception {
            // Given a handler whose invoke() throws a VirtualMachineError, and translators that would accept it
            CountingTranslator translator = new CountingTranslator("translated");

            // When it is called
            Exchange exchange = call(
                    scenario(ScriptedTool.throwing(new InternalError("handler fault")), customizer(mapper -> mapper.on(
                                    Throwable.class, translator)
                            .on(InternalError.class, translator::translate))));

            // Then the answer is the 500 internal error with exactly one terminal event, and no translator ran
            assertInternalError(exchange);
            assertThat(exchange.terminals()).hasSize(1);
            assertThat(translator.invocations).as("translator invocations").hasValue(0);
        }

        @Test
        @DisplayName("a failed invocation future with the same exception answers the same tool error")
        void shouldAnswerToolErrorForFailedInvocationFuture() throws Exception {
            Exchange translated = call(scenario(
                    ScriptedTool.failing(new IllegalStateException("secret sku 77")),
                    customizer(mapper ->
                            mapper.on(IllegalStateException.class, e -> new McpToolErrorException("Out of stock")))));

            assertTextToolError(translated, "Out of stock");
            assertThat(new String(translated.body(), UTF_8)).doesNotContain("secret sku 77");
            assertSameAnswer(translated, call(scenario(ScriptedTool.returning(McpToolResult.error("Out of stock")))));
        }

        @Test
        @DisplayName("the translation context is the tool name, never the failure's message")
        void shouldPassTheToolNameAsTranslationContext() throws Exception {
            ContextCapturingTranslator translator = new ContextCapturingTranslator();
            Exchange exchange = call(scenario(
                    ScriptedTool.throwing(new IllegalStateException("secret sku 77")),
                    customizer(mapper -> mapper.on(IllegalStateException.class, translator))));

            assertThat(translator.contexts).containsExactly(TOOL);
            assertTextToolError(exchange, "Out of stock");
        }

        @Test
        @DisplayName("a translator registered for a superclass translates the thrown subclass")
        void shouldTranslateThroughASuperclassTranslator() throws Exception {
            Exchange exchange = call(scenario(
                    ScriptedTool.throwing(new IllegalStateException("detail")),
                    customizer(
                            mapper -> mapper.on(RuntimeException.class, e -> new McpToolErrorException("runtime")))));

            assertTextToolError(exchange, "runtime");
        }

        @Test
        @DisplayName("the translator of the nearest superclass wins")
        void shouldUseTheNearestSuperclassTranslator() throws Exception {
            Exchange exchange =
                    call(scenario(ScriptedTool.throwing(new OutOfStockException()), customizer(mapper -> mapper.on(
                                    RuntimeException.class, e -> new McpToolErrorException("runtime"))
                            .on(IllegalStateException.class, e -> new McpToolErrorException("state")))));

            assertTextToolError(exchange, "state");
        }

        @Test
        @DisplayName("a translator never matches a cause of the thrown exception")
        void shouldNotTranslateACause() throws Exception {
            Exchange exchange = call(scenario(
                    ScriptedTool.throwing(new RuntimeException("wrapper", new IllegalStateException("cause"))),
                    customizer(mapper ->
                            mapper.on(IllegalStateException.class, e -> new McpToolErrorException("state")))));

            assertInternalError(exchange);
        }

        @Test
        @DisplayName("a translation to a recognized framework exception is classified as that exception")
        void shouldClassifyATranslatedFrameworkException() throws Exception {
            Exchange exchange = call(scenario(
                    ScriptedTool.throwing(new AppFailure()),
                    customizer(mapper -> mapper.on(
                            AppFailure.class,
                            e -> new TooManyRequestsException("translated", Duration.ofMillis(2500))))));

            assertRateLimited(exchange, "3");
        }

        @Test
        @DisplayName("a handler that throws McpToolErrorException itself answers a tool error without a translator")
        void shouldAnswerToolErrorForAThrownToolErrorException() throws Exception {
            Exchange thrown = call(scenario(ScriptedTool.throwing(new McpToolErrorException("Out of stock"))));
            Exchange failed = call(scenario(ScriptedTool.failing(new McpToolErrorException("Out of stock"))));

            assertTextToolError(thrown, "Out of stock");
            assertTextToolError(failed, "Out of stock");
        }

        @Test
        @DisplayName("the dispatcher's test constructor carries the default mapper")
        void shouldRecognizeAToolErrorExceptionThroughTheTestConstructor() throws Exception {
            Scenario scenario = scenario(ScriptedTool.throwing(new McpToolErrorException("Out of stock")));
            McpRequestDispatcher dispatcher = new McpRequestDispatcher(
                    scenario.config(),
                    scenario.securityRuntime(),
                    Set.of(scenario.observer()),
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    httpConfig(),
                    McpToolRegistry.build(Set.copyOf(scenario.tools())),
                    permittingPolicyEnforcer(),
                    NO_OP_CONTEXT_HOLDER,
                    new CorrelationContextFactory(Optional.empty()));

            assertTextToolError(call(scenario, dispatcher), "Out of stock");
        }

        @Test
        @DisplayName("the dispatcher's admission constructor carries the default mapper")
        void shouldRecognizeAToolErrorExceptionThroughTheAdmissionConstructor() throws Exception {
            Scenario scenario = scenario(ScriptedTool.failing(new McpToolErrorException("Out of stock")));
            McpToolRegistry registry = McpToolRegistry.build(Set.copyOf(scenario.tools()));
            McpRequestDispatcher dispatcher = new McpRequestDispatcher(
                    scenario.config(),
                    scenario.securityRuntime(),
                    Set.of(scenario.observer()),
                    Set.of(),
                    Set.of(),
                    Set.of(),
                    httpConfig(),
                    registry,
                    permittingPolicyEnforcer(),
                    McpToolAdmission.noPolicy(),
                    NO_OP_CONTEXT_HOLDER,
                    new CorrelationContextFactory(Optional.empty()));

            assertTextToolError(call(scenario, dispatcher), "Out of stock");
        }
    }

    @Nested
    @DisplayName("customizer composition")
    class Composition {

        @Test
        @DisplayName("the customizer later in OrderedExtension priority order wins for the same class")
        void shouldLetTheLaterPriorityWin() throws Exception {
            OrderedCustomizer first = new OrderedCustomizer(ExtensionPhase.APPLICATION, -10, "z-first", "first");
            OrderedCustomizer second = new OrderedCustomizer(ExtensionPhase.APPLICATION, 10, "a-second", "second");

            assertTextToolError(call(scenario(stateFailure(), second, first)), "second");
            assertTextToolError(call(scenario(stateFailure(), first, second)), "second");
        }

        @Test
        @DisplayName("the customizer later in orderKey order wins at equal priority")
        void shouldLetTheLaterOrderKeyWin() throws Exception {
            OrderedCustomizer first = new OrderedCustomizer(ExtensionPhase.APPLICATION, 0, "a-first", "first");
            OrderedCustomizer second = new OrderedCustomizer(ExtensionPhase.APPLICATION, 0, "b-second", "second");

            assertTextToolError(call(scenario(stateFailure(), second, first)), "second");
            assertTextToolError(call(scenario(stateFailure(), first, second)), "second");
        }

        @Test
        @DisplayName("a customizer in a later phase wins over a higher priority in an earlier phase")
        void shouldLetTheLaterPhaseWin() throws Exception {
            OrderedCustomizer first = new OrderedCustomizer(ExtensionPhase.SYSTEM_FIRST, 100, "z-first", "first");
            OrderedCustomizer second = new OrderedCustomizer(ExtensionPhase.SYSTEM_LAST, -100, "a-second", "second");

            assertTextToolError(call(scenario(stateFailure(), second, first)), "second");
            assertTextToolError(call(scenario(stateFailure(), first, second)), "second");
        }

        @Test
        @DisplayName("a later registration for the same class within one customizer wins")
        void shouldLetTheLaterRegistrationWin() throws Exception {
            Exchange exchange = call(scenario(stateFailure(), customizer(mapper -> mapper.on(
                            IllegalStateException.class, e -> new McpToolErrorException("first"))
                    .on(IllegalStateException.class, e -> new McpToolErrorException("second")))));

            assertTextToolError(exchange, "second");
        }

        @Test
        @DisplayName("the mapper is assembled once at startup, not per call")
        void shouldAssembleTheMapperOnceAtStartup() throws Exception {
            AtomicInteger customizations = new AtomicInteger();
            Scenario scenario = scenario(stateFailure(), customizer(mapper -> {
                customizations.incrementAndGet();
                mapper.on(IllegalStateException.class, e -> new McpToolErrorException("Out of stock"));
            }));
            TranslationComponent component = compose(scenario);
            McpRequestDispatcher dispatcher = component.dispatcher();
            assertThat(customizations).as("customizations after startup").hasValue(1);

            Started started = start(scenario, dispatcher);
            Exchange firstCall = send(started, scenario);
            assertTextToolError(firstCall, "Out of stock");
            scenario.observer().reset();
            assertTextToolError(send(started, scenario), "Out of stock");
            assertThat(customizations).as("customizations after two calls").hasValue(1);
        }

        @Test
        @DisplayName("a customizer that throws fails startup")
        void shouldFailStartupWhenACustomizerThrows() {
            CustomizerFailure failure = new CustomizerFailure();
            TranslationComponent component = compose(scenario(stateFailure(), customizer(mapper -> {
                throw failure;
            })));

            assertThatThrownBy(component::dispatcher)
                    .satisfies(thrown -> assertThat(causeChain(thrown)).contains(failure));
        }
    }

    @Nested
    @DisplayName("a translator that fails")
    class FailingTranslator {

        @Test
        @DisplayName("a translator that throws leaves the failure untranslated and is logged by class name only")
        void shouldLeaveTheFailureWhenTheTranslatorThrows() throws Exception {
            ThrowingTranslator translator = new ThrowingTranslator();
            try (LogCapture log = LogCapture.start()) {
                Exchange exchange = call(scenario(
                        ScriptedTool.throwing(new IllegalStateException("boom")),
                        customizer(mapper -> mapper.on(IllegalStateException.class, translator))));

                assertThat(translator.invocations).as("translator invocations").hasValue(1);
                assertInternalError(exchange);
                assertThat(log.text()).contains(ThrowingTranslator.class.getSimpleName());
                assertThat(log.text()).doesNotContain("leak 1234").doesNotContain("boom");
            }
        }

        @Test
        @DisplayName("a translator that returns null leaves the failure untranslated and is logged by class name only")
        void shouldLeaveTheFailureWhenTheTranslatorReturnsNull() throws Exception {
            NullTranslator translator = new NullTranslator();
            try (LogCapture log = LogCapture.start()) {
                Exchange exchange = call(scenario(
                        ScriptedTool.failing(new IllegalStateException("boom")),
                        customizer(mapper -> mapper.on(IllegalStateException.class, translator))));

                assertThat(translator.invocations).as("translator invocations").hasValue(1);
                assertInternalError(exchange);
                assertThat(log.text()).contains(NullTranslator.class.getSimpleName());
                assertThat(log.text()).doesNotContain("boom");
            }
        }

        @Test
        @DisplayName(
                "a translator that throws an AssertionError, a StackOverflowError or a LinkageError leaves the failure")
        void shouldLeaveTheFailureWhenTheTranslatorThrowsAnError() throws Exception {
            List<Supplier<Error>> errors = List.of(
                    () -> new AssertionError("leak 1234"),
                    () -> new StackOverflowError("leak 1234"),
                    () -> new NoClassDefFoundError("leak 1234"));
            for (Supplier<Error> error : errors) {
                ErrorThrowingTranslator translator = new ErrorThrowingTranslator(error);
                try (LogCapture log = LogCapture.start()) {
                    Exchange exchange = call(scenario(
                            ScriptedTool.throwing(new IllegalStateException("boom")),
                            customizer(mapper -> mapper.on(IllegalStateException.class, translator))));

                    assertThat(translator.invocations)
                            .as("translator invocations")
                            .hasValue(1);
                    assertInternalError(exchange);
                    assertThat(log.text()).contains(ErrorThrowingTranslator.class.getSimpleName());
                    assertThat(log.text()).doesNotContain("leak 1234").doesNotContain("boom");
                }
            }
        }

        @Test
        @DisplayName("an unmatched failure with no recognized cause answers the internal error")
        void shouldAnswerInternalErrorForAnUnmatchedFailure() throws Exception {
            Exchange exchange = call(scenario(
                    ScriptedTool.throwing(new IllegalStateException("boom")),
                    customizer(mapper -> mapper.on(AppFailure.class, e -> new McpToolErrorException("app")))));

            assertInternalError(exchange);
        }
    }

    @Nested
    @DisplayName("the nearest recognized exception")
    class NearestRecognized {

        @Test
        @DisplayName("a rate-limit failure caused by a translatable application exception still answers 429")
        void shouldAnswerRateLimitWhenOnlyTheCauseHasATranslator() throws Exception {
            CountingTranslator causeTranslator = new CountingTranslator("Slow down");
            TooManyRequestsException failure = new TooManyRequestsException("hidden", Duration.ofMillis(2500));
            failure.initCause(new AppFailure());

            Exchange exchange = call(scenario(
                    ScriptedTool.throwing(failure),
                    customizer(mapper -> mapper.on(AppFailure.class, causeTranslator::translate))));

            assertRateLimited(exchange, "3");
            assertThat(causeTranslator.invocations)
                    .as("cause translator invocations")
                    .hasValue(0);
        }

        @Test
        @DisplayName("a translator registered for TooManyRequestsException answers a tool error")
        void shouldAnswerToolErrorWhenTheRateLimitFailureItselfIsTranslated() throws Exception {
            TooManyRequestsException failure = new TooManyRequestsException("hidden", Duration.ofMillis(2500));
            failure.initCause(new AppFailure());

            Exchange exchange = call(scenario(
                    ScriptedTool.throwing(failure),
                    customizer(mapper ->
                            mapper.on(TooManyRequestsException.class, e -> new McpToolErrorException("Slow down")))));

            assertTextToolError(exchange, "Slow down");
            assertThat(exchange.header("Retry-After")).isEmpty();
            assertThat(exchange.header("Cache-Control")).isEmpty();
        }

        @Test
        @DisplayName("an McpToolErrorException found as a cause answers a tool error")
        void shouldRecognizeAToolErrorExceptionCause() throws Exception {
            Exchange exchange = call(scenario(
                    ScriptedTool.failing(new RuntimeException("wrapper", new McpToolErrorException("Out of stock")))));

            assertTextToolError(exchange, "Out of stock");
        }

        @Test
        @DisplayName("an McpToolErrorException nearer than a rate-limit cause answers a tool error")
        void shouldPreferANearerToolErrorException() throws Exception {
            Exchange exchange = call(scenario(ScriptedTool.throwing(new McpToolErrorException(
                    "Out of stock", new TooManyRequestsException("hidden", Duration.ofSeconds(1))))));

            assertTextToolError(exchange, "Out of stock");
        }

        @Test
        @DisplayName("a rate-limit failure nearer than an McpToolErrorException cause answers 429")
        void shouldPreferANearerRateLimitFailure() throws Exception {
            TooManyRequestsException failure = new TooManyRequestsException("hidden", Duration.ofMillis(2500));
            failure.initCause(new McpToolErrorException("Out of stock"));

            assertRateLimited(call(scenario(ScriptedTool.throwing(failure))), "3");
        }

        @Test
        @DisplayName("an McpToolErrorException eight causes deep is still recognized")
        void shouldRecognizeAToolErrorExceptionEightCausesDeep() throws Exception {
            Exchange exchange = call(scenario(ScriptedTool.throwing(wrapped(new McpToolErrorException("deep"), 8))));

            assertTextToolError(exchange, "deep");
        }

        @Test
        @DisplayName("a rate-limit failure eight causes deep is recognized, the boundary the walk keeps today")
        void shouldRecognizeARateLimitFailureEightCausesDeep() throws Exception {
            Exchange exchange = call(scenario(ScriptedTool.throwing(
                    wrapped(new TooManyRequestsException("hidden", Duration.ofMillis(2500)), 8))));

            assertRateLimited(exchange, "3");
        }

        @Test
        @DisplayName("an McpToolErrorException nine causes deep is beyond the walk and answers the internal error")
        void shouldNotRecognizeAToolErrorExceptionNineCausesDeep() throws Exception {
            assertInternalError(call(scenario(ScriptedTool.throwing(wrapped(new McpToolErrorException("deep"), 9)))));
        }
    }

    @Nested
    @DisplayName("a tool error exception built from an error result")
    class ErrorResult {

        @Test
        @DisplayName("a returned text-only error result answers the reference a message translation must equal")
        void shouldAnswerAReturnedTextErrorResult() throws Exception {
            assertTextToolError(
                    call(scenario(ScriptedTool.returning(McpToolResult.error("Out of stock")))), "Out of stock");
        }

        @Test
        @DisplayName("a returned rich error result answers the reference a result translation must equal")
        void shouldAnswerAReturnedRichErrorResult() throws Exception {
            assertRichToolError(
                    call(scenario(ScriptedTool.returning(richErrorResult()).withOutputSchema(NAME_OUTPUT_SCHEMA))));
        }

        @Test
        @DisplayName("returned over-cap and mismatched error results fail as the reference a translation must equal")
        void shouldFailReturnedOverCapAndMismatchedErrorResults() throws Exception {
            Exchange overCap =
                    call(scenario(config(1_024), ScriptedTool.returning(McpToolResult.error("x".repeat(5_000)))));
            Exchange mismatched = call(scenario(ScriptedTool.returning(
                            McpToolResult.errorContent(List.of(new McpContent.Text("Out of stock")), Map.of("name", 7)))
                    .withOutputSchema(NAME_OUTPUT_SCHEMA)));

            assertThat(overCap.terminal()).isEqualTo(SERIALIZATION);
            assertThat(overCap.status()).isEqualTo(500);
            assertInternalErrorBody(overCap);
            assertThat(mismatched.terminal()).isEqualTo(OUTPUT_VALIDATION);
            assertThat(mismatched.status()).isEqualTo(500);
            assertInternalErrorBody(mismatched);
        }

        @Test
        @DisplayName("answers with that result's content items and structured content, exactly as if returned")
        void shouldAnswerExactlyAsTheReturnedErrorResult() throws Exception {
            McpToolResult<Map<String, Object>> errorResult = richErrorResult();

            Exchange translated = call(scenario(
                    ScriptedTool.throwing(new IllegalStateException("secret sku 77"))
                            .withOutputSchema(NAME_OUTPUT_SCHEMA),
                    customizer(mapper ->
                            mapper.on(IllegalStateException.class, e -> new McpToolErrorException(errorResult)))));

            assertRichToolError(translated);
            assertThat(new String(translated.body(), UTF_8)).doesNotContain("secret sku 77");
            assertSameAnswer(
                    translated,
                    call(scenario(ScriptedTool.returning(errorResult).withOutputSchema(NAME_OUTPUT_SCHEMA))));
        }

        @Test
        @DisplayName("an over-cap translated error result answers the serialization fallback, as a returned one does")
        void shouldAnswerSerializationFallbackForAnOverCapResult() throws Exception {
            McpToolResult<Void> oversized = McpToolResult.error("x".repeat(5_000));
            McpServerConfig capped = config(1_024);

            Exchange translated = call(scenario(
                    capped,
                    ScriptedTool.throwing(new IllegalStateException("detail")),
                    customizer(mapper ->
                            mapper.on(IllegalStateException.class, e -> new McpToolErrorException(oversized)))));

            assertThat(translated.terminal()).isEqualTo(SERIALIZATION);
            assertThat(translated.status()).isEqualTo(500);
            assertThat(translated.headers()).containsExactlyElementsOf(SSE_HEADERS);
            assertInternalErrorBody(translated);
            assertSameAnswer(translated, call(scenario(capped, ScriptedTool.returning(oversized))));
        }

        @Test
        @DisplayName(
                "structured content that does not fit the output type fails output validation, as a returned one does")
        void shouldFailOutputValidationForMismatchedStructuredContent() throws Exception {
            McpToolResult<Map<String, Object>> mismatched =
                    McpToolResult.errorContent(List.of(new McpContent.Text("Out of stock")), Map.of("name", 7));

            Exchange translated = call(scenario(
                    ScriptedTool.throwing(new IllegalStateException("detail")).withOutputSchema(NAME_OUTPUT_SCHEMA),
                    customizer(mapper ->
                            mapper.on(IllegalStateException.class, e -> new McpToolErrorException(mismatched)))));

            assertThat(translated.terminal()).isEqualTo(OUTPUT_VALIDATION);
            assertThat(translated.status()).isEqualTo(500);
            assertThat(translated.headers()).containsExactlyElementsOf(SSE_HEADERS);
            assertInternalErrorBody(translated);
            assertSameAnswer(
                    translated,
                    call(scenario(ScriptedTool.returning(mismatched).withOutputSchema(NAME_OUTPUT_SCHEMA))));
        }

        @Test
        @DisplayName("errorResult() is the given result, or a text-only error result of the message")
        void shouldExposeTheErrorResult() {
            McpToolResult<Void> given = McpToolResult.errorContent(List.of(new McpContent.Text("given")));
            RuntimeException cause = new RuntimeException("cause");

            assertThat(new McpToolErrorException("Out of stock").errorResult())
                    .isEqualTo(McpToolResult.error("Out of stock"));
            assertThat(new McpToolErrorException("Out of stock", cause).errorResult())
                    .isEqualTo(McpToolResult.error("Out of stock"));
            assertThat(new McpToolErrorException(given).errorResult()).isSameAs(given);
            assertThat(new McpToolErrorException(given, cause).errorResult()).isSameAs(given);
            assertThat(new McpToolErrorException(given, cause).getCause()).isSameAs(cause);
        }

        @Test
        @DisplayName("a null or blank message, a null result and a non-error result are rejected")
        void shouldRejectInvalidConstructorArguments() {
            RuntimeException cause = new RuntimeException("cause");

            assertThatThrownBy(() -> new McpToolErrorException((String) null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new McpToolErrorException("  ")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new McpToolErrorException("")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new McpToolErrorException((String) null, cause))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new McpToolErrorException(" \t", cause))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new McpToolErrorException((McpToolResult<?>) null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new McpToolErrorException((McpToolResult<?>) null, cause))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new McpToolErrorException(McpToolResult.text("fine")))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new McpToolErrorException(McpToolResult.text("fine"), cause))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("failures that are not translated")
    class NotTranslated {

        @Test
        @DisplayName("a preparation failure keeps the internal error")
        void shouldNotTranslateAPreparationFailure() throws Exception {
            CountingTranslator translator = new CountingTranslator("translated");
            Exchange exchange = call(
                    scenario(ScriptedTool.failingPreparation(new IllegalStateException("prepare")), all(translator)));

            assertInternalError(exchange);
            assertThat(translator.invocations).as("translator invocations").hasValue(0);
        }

        @Test
        @DisplayName("an McpToolErrorException thrown in preparation keeps the internal error")
        void shouldNotRecognizeAToolErrorExceptionFromPreparation() throws Exception {
            CountingTranslator translator = new CountingTranslator("translated");
            Exchange exchange = call(
                    scenario(ScriptedTool.failingPreparation(new McpToolErrorException("prepared")), all(translator)));

            assertInternalError(exchange);
            assertThat(translator.invocations).as("translator invocations").hasValue(0);
        }

        @Test
        @DisplayName("a null invocation future and a null result keep the internal error")
        void shouldNotTranslateANullResult() throws Exception {
            CountingTranslator translator = new CountingTranslator("translated");

            assertInternalError(call(scenario(ScriptedTool.invoking(() -> null), all(translator))));
            assertInternalError(
                    call(scenario(ScriptedTool.invoking(() -> Future.succeededFuture(null)), all(translator))));
            assertThat(translator.invocations).as("translator invocations").hasValue(0);
        }

        @Test
        @DisplayName("a normalization failure keeps the serialization fallback")
        void shouldNotTranslateANormalizationFailure() throws Exception {
            CountingTranslator translator = new CountingTranslator("translated");
            Map<String, Object> cyclic = new HashMap<>();
            cyclic.put("self", cyclic);

            Exchange exchange =
                    call(scenario(ScriptedTool.returning(McpToolResult.structured(cyclic)), all(translator)));

            assertThat(exchange.terminal()).isEqualTo(SERIALIZATION);
            assertThat(exchange.status()).isEqualTo(500);
            assertThat(exchange.headers()).containsExactlyElementsOf(SSE_HEADERS);
            assertInternalErrorBody(exchange);
            assertThat(translator.invocations).as("translator invocations").hasValue(0);
        }

        @Test
        @DisplayName("an output validation failure keeps the output validation fallback")
        void shouldNotTranslateAnOutputValidationFailure() throws Exception {
            CountingTranslator translator = new CountingTranslator("translated");
            Exchange exchange = call(scenario(
                    ScriptedTool.returning(McpToolResult.structured(Map.of("other", "x")))
                            .withOutputSchema(NAME_OUTPUT_SCHEMA),
                    all(translator)));

            assertThat(exchange.terminal()).isEqualTo(OUTPUT_VALIDATION);
            assertThat(exchange.status()).isEqualTo(500);
            assertThat(exchange.headers()).containsExactlyElementsOf(SSE_HEADERS);
            assertInternalErrorBody(exchange);
            assertThat(translator.invocations).as("translator invocations").hasValue(0);
        }

        @Test
        @DisplayName("a VirtualMachineError from the handler is neither translated nor a tool error")
        void shouldNotTranslateAVirtualMachineError() throws Exception {
            CountingTranslator translator = new CountingTranslator("translated");
            McpExceptionMapperCustomizer everyVirtualMachineError =
                    customizer(mapper -> mapper.on(Throwable.class, translator)
                            .on(VirtualMachineError.class, translator::translate)
                            .on(StackOverflowError.class, translator::translate)
                            .on(InternalError.class, translator::translate));

            assertInternalError(call(scenario(
                    ScriptedTool.throwing(new StackOverflowError("handler recursion")), everyVirtualMachineError)));
            assertInternalError(
                    call(scenario(ScriptedTool.failing(new InternalError("handler fault")), everyVirtualMachineError)));
            assertThat(translator.invocations).as("translator invocations").hasValue(0);
        }

        @Test
        @DisplayName("input validation and input processing failures stay their own tool errors, never HANDLER")
        void shouldKeepInputFailuresOutOfHandlerClassification() throws Exception {
            CountingTranslator translator = new CountingTranslator("translated");

            Exchange invalid = call(scenario(
                    ScriptedTool.returning(McpToolResult.text("unused")).withInputSchema(COUNT_INPUT_SCHEMA),
                    all(translator)));
            Exchange rejected = call(scenario(
                    ScriptedTool.failingPreparation(new McpInputRejectionException("Invalid input")), all(translator)));

            assertThat(invalid.status()).isEqualTo(200);
            assertThat(invalid.headers()).containsExactlyElementsOf(SSE_HEADERS);
            JsonObject invalidResult = invalid.message().getJsonObject("result");
            assertThat(invalidResult).as("result of %s", invalid.message()).isNotNull();
            assertThat(invalidResult.getBoolean("isError")).isTrue();
            assertThat(invalidResult.getJsonArray("content")).hasSize(1);
            assertThat(invalidResult.getJsonArray("content").getJsonObject(0).getString("type"))
                    .isEqualTo("text");
            assertThat(invalid.terminal())
                    .isEqualTo(new Terminal(
                            McpOutcome.TOOL_ERROR, McpErrorType.INPUT_VALIDATION, McpResultType.COMPLETE, 200, null));
            assertThat(rejected.status()).isEqualTo(200);
            assertThat(rejected.headers()).containsExactlyElementsOf(SSE_HEADERS);
            JsonObject rejectedResult = rejected.message().getJsonObject("result");
            assertThat(rejectedResult).as("result of %s", rejected.message()).isNotNull();
            assertThat(rejectedResult.getBoolean("isError")).isTrue();
            assertThat(rejectedResult.getJsonArray("content"))
                    .isEqualTo(new JsonArray()
                            .add(new JsonObject().put("type", "text").put("text", "Invalid input")));
            assertThat(rejected.terminal())
                    .isEqualTo(new Terminal(
                            McpOutcome.TOOL_ERROR, McpErrorType.INPUT_PROCESSING, McpResultType.COMPLETE, 200, null));
            assertThat(translator.invocations).as("translator invocations").hasValue(0);
        }

        @Test
        @DisplayName("an exception while settling a translated result answers the internal error, untranslated")
        void shouldNotTranslateAFailureWhileSettlingATranslatedResult() throws Exception {
            SettlingTrap trap = new SettlingTrap();
            CountingTranslator settlingTranslator = new CountingTranslator("settling translated");
            Scenario scenario =
                    scenario(ScriptedTool.throwing(new IllegalStateException("detail")), customizer(mapper -> mapper.on(
                                    IllegalStateException.class, e -> {
                                        trap.arm(new SettlingFailure());
                                        return new McpToolErrorException("Out of stock");
                                    })
                            .on(SettlingFailure.class, settlingTranslator::translate)));

            MockedCall call = MockedCall.dispatch(vertx, compose(scenario).dispatcher(), scenario.observer(), trap);

            assertThat(trap.fired()).as("settling the translated result threw").isTrue();
            call.assertInternalError();
            assertThat(settlingTranslator.invocations)
                    .as("settling translator invocations")
                    .hasValue(0);
        }

        @Test
        @DisplayName("an McpToolErrorException while settling a translated result answers the internal error")
        void shouldNotRecognizeAToolErrorExceptionWhileSettlingATranslatedResult() throws Exception {
            SettlingTrap trap = new SettlingTrap();
            Scenario scenario = scenario(
                    ScriptedTool.failing(new IllegalStateException("detail")),
                    customizer(mapper -> mapper.on(IllegalStateException.class, e -> {
                        trap.arm(new McpToolErrorException("settling"));
                        return new McpToolErrorException("Out of stock");
                    })));

            MockedCall call = MockedCall.dispatch(vertx, compose(scenario).dispatcher(), scenario.observer(), trap);

            assertThat(trap.fired()).as("settling the translated result threw").isTrue();
            call.assertInternalError();
        }

        @Test
        @DisplayName("an McpToolErrorException while settling a returned result answers the internal error")
        void shouldNotRecognizeAToolErrorExceptionWhileSettlingAReturnedResult() throws Exception {
            SettlingTrap trap = new SettlingTrap();
            Scenario scenario = scenario(ScriptedTool.invoking(() -> {
                trap.arm(new McpToolErrorException("settling"));
                return Future.succeededFuture(McpToolResult.error("returned"));
            }));

            MockedCall call = MockedCall.dispatch(vertx, compose(scenario).dispatcher(), scenario.observer(), trap);

            assertThat(trap.fired()).as("settling the returned result threw").isTrue();
            call.assertInternalError();
        }
    }

    // --- Assertions ---

    private static void assertTextToolError(Exchange exchange, String expectedText) {
        assertThat(exchange.status()).as("status of %s", exchange.message()).isEqualTo(200);
        assertThat(exchange.headers()).containsExactlyElementsOf(SSE_HEADERS);
        JsonObject result = exchange.message().getJsonObject("result");
        assertThat(result).as("result of %s", exchange.message()).isNotNull();
        assertThat(result.getBoolean("isError")).isTrue();
        assertThat(result.getJsonArray("content"))
                .isEqualTo(
                        new JsonArray().add(new JsonObject().put("type", "text").put("text", expectedText)));
        assertThat(result.containsKey("structuredContent")).isFalse();
        assertThat(exchange.terminal()).isEqualTo(TOOL_ERROR);
    }

    /** An error result with two content items and structured content that fits {@link #NAME_OUTPUT_SCHEMA}. */
    private static McpToolResult<Map<String, Object>> richErrorResult() {
        return McpToolResult.errorContent(
                List.of(
                        new McpContent.Text("Out of stock"),
                        new McpContent.ResourceLink(
                                "https://example.com/catalog/77", "catalog", null, null, "text/html")),
                Map.of("name", "widget"));
    }

    private static void assertRichToolError(Exchange exchange) {
        assertThat(exchange.status()).as("status of %s", exchange.message()).isEqualTo(200);
        assertThat(exchange.headers()).containsExactlyElementsOf(SSE_HEADERS);
        JsonObject result = exchange.message().getJsonObject("result");
        assertThat(result).as("result of %s", exchange.message()).isNotNull();
        assertThat(result.getBoolean("isError")).isTrue();
        assertThat(result.getJsonArray("content"))
                .isEqualTo(new JsonArray()
                        .add(new JsonObject().put("type", "text").put("text", "Out of stock"))
                        .add(new JsonObject()
                                .put("type", "resource_link")
                                .put("uri", "https://example.com/catalog/77")
                                .put("name", "catalog")
                                .put("mimeType", "text/html")));
        assertThat(result.getJsonObject("structuredContent")).isEqualTo(new JsonObject().put("name", "widget"));
        assertThat(exchange.terminal()).isEqualTo(TOOL_ERROR);
    }

    private static void assertInternalError(Exchange exchange) {
        assertThat(exchange.status()).as("status of %s", exchange.message()).isEqualTo(500);
        assertThat(exchange.headers()).containsExactlyElementsOf(SSE_HEADERS);
        assertInternalErrorBody(exchange);
        assertThat(exchange.terminal()).isEqualTo(INTERNAL);
    }

    private static void assertInternalErrorBody(Exchange exchange) {
        assertThat(exchange.message())
                .isEqualTo(new JsonObject()
                        .put("jsonrpc", "2.0")
                        .put("id", 1)
                        .put(
                                "error",
                                new JsonObject()
                                        .put("code", INTERNAL_ERROR_CODE)
                                        .put("message", "Internal error")));
    }

    private static void assertRateLimited(Exchange exchange, String expectedRetryAfter) {
        assertThat(exchange.status()).as("status of %s", exchange.message()).isEqualTo(429);
        assertThat(exchange.header("content-type")).contains("text/event-stream");
        assertThat(exchange.header("Cache-Control")).contains("no-store");
        assertThat(exchange.header("Retry-After")).contains(expectedRetryAfter);
        assertThat(exchange.message())
                .isEqualTo(new JsonObject()
                        .put("jsonrpc", "2.0")
                        .put("id", 1)
                        .put(
                                "error",
                                new JsonObject().put("code", RATE_LIMIT_CODE).put("message", "Rate limit exceeded")));
        assertThat(exchange.terminal()).isEqualTo(RATE_LIMITED);
    }

    /** Asserts that two calls answered with the same status, headers, body bytes and terminal tuple. */
    private static void assertSameAnswer(Exchange actual, Exchange expected) {
        assertThat(actual.status()).isEqualTo(expected.status());
        assertThat(actual.headers()).isEqualTo(expected.headers());
        assertThat(new String(actual.body(), UTF_8)).isEqualTo(new String(expected.body(), UTF_8));
        assertThat(actual.terminal()).isEqualTo(expected.terminal());
    }

    private static List<Throwable> causeChain(Throwable thrown) {
        List<Throwable> chain = new ArrayList<>();
        for (Throwable current = thrown; current != null && chain.size() < 16; current = current.getCause()) {
            chain.add(current);
        }
        return chain;
    }

    private static Throwable wrapped(Throwable innermost, int wrappers) {
        Throwable current = innermost;
        for (int i = 0; i < wrappers; i++) {
            current = new RuntimeException("wrapper-" + i, current);
        }
        return current;
    }

    // --- Scenario and composition ---

    /** One composed server: its configuration, customizers, tools and the lifecycle observer it reports to. */
    record Scenario(
            McpServerConfig config,
            List<McpExceptionMapperCustomizer> customizers,
            List<McpToolInvoker> tools,
            RecordingObserver observer,
            RecordingSecurityRuntime securityRuntime) {}

    private static Scenario scenario(McpToolInvoker tool, McpExceptionMapperCustomizer... customizers) {
        return scenario(config(null), tool, customizers);
    }

    private static Scenario scenario(
            McpServerConfig config, McpToolInvoker tool, McpExceptionMapperCustomizer... customizers) {
        return new Scenario(
                config, List.of(customizers), List.of(tool), new RecordingObserver(), new RecordingSecurityRuntime());
    }

    private static McpServerConfig config(@Nullable Integer outputMaxBytes) {
        McpServerConfig.McpServerConfigBuilder builder = McpServerConfig.builder()
                .enabled(true)
                .serverName("failure-translation")
                .serverVersion("1.0");
        if (outputMaxBytes != null) {
            builder.outputMaxBytes(outputMaxBytes);
        }
        return builder.build();
    }

    private static HttpConfig httpConfig() {
        return HttpConfig.builder().idleTimeoutSeconds(60).build();
    }

    private static McpPolicyEnforcer permittingPolicyEnforcer() {
        McpPolicyEnforcer policyEnforcer = mock(McpPolicyEnforcer.class);
        when(policyEnforcer.decide(any(), any()))
                .thenReturn(Future.succeededFuture(AuthorizationDecision.permit("PERMITTED")));
        return policyEnforcer;
    }

    private static TranslationComponent compose(Scenario scenario) {
        return DaggerMcpToolFailureTranslationTest_TranslationComponent.factory()
                .create(scenario);
    }

    /** A customizer in the default phase and priority, with a unique order key. */
    private static McpExceptionMapperCustomizer customizer(Consumer<McpExceptionMapper> body) {
        return new LambdaCustomizer("customizer-" + CUSTOMIZER_KEYS.incrementAndGet(), body);
    }

    /** A customizer registering {@code translator} for every exception class. */
    private static McpExceptionMapperCustomizer all(CountingTranslator translator) {
        return customizer(mapper -> mapper.on(Throwable.class, translator));
    }

    private static ScriptedTool stateFailure() {
        return ScriptedTool.throwing(new IllegalStateException("detail"));
    }

    private static final AtomicInteger CUSTOMIZER_KEYS = new AtomicInteger();

    /**
     * The test graph: the production {@link McpServerModule} with the scenario's contributions. Built only through
     * the module's own bindings, so the dispatcher's mapper is whatever the module assembles.
     */
    @Singleton
    @Component(modules = {McpServerModule.class, ScenarioModule.class})
    interface TranslationComponent {

        McpRequestDispatcher dispatcher();

        @Component.Factory
        interface Factory {
            TranslationComponent create(@BindsInstance Scenario scenario);
        }
    }

    /** Contributes the scenario's customizers, tools and observer, and the bindings an application graph owns. */
    @Module
    abstract static class ScenarioModule {
        private ScenarioModule() {}

        @Provides
        @ElementsIntoSet
        static Set<McpExceptionMapperCustomizer> exceptionMapperCustomizers(Scenario scenario) {
            return new LinkedHashSet<>(scenario.customizers());
        }

        @Provides
        @ElementsIntoSet
        static Set<McpToolInvoker> tools(Scenario scenario) {
            return new LinkedHashSet<>(scenario.tools());
        }

        @Provides
        @ElementsIntoSet
        static Set<McpRequestLifecycleObserver> observers(Scenario scenario) {
            return Set.of(scenario.observer());
        }

        @Provides
        static McpServerConfig config(Scenario scenario) {
            return scenario.config();
        }

        @Provides
        static SecurityRuntime securityRuntime(Scenario scenario) {
            return scenario.securityRuntime();
        }

        @Provides
        @Singleton
        static HttpConfig httpConfig() {
            return McpToolFailureTranslationTest.httpConfig();
        }

        @Provides
        @Singleton
        static McpPolicyEnforcer policyEnforcer() {
            return permittingPolicyEnforcer();
        }

        @Provides
        static ContextHolder contextHolder() {
            return NO_OP_CONTEXT_HOLDER;
        }

        @Provides
        @Singleton
        static CorrelationContextFactory correlationContextFactory() {
            return new CorrelationContextFactory(Optional.empty());
        }
    }

    // --- Router harness ---

    private record Started(int port) {}

    private Exchange call(Scenario scenario) throws Exception {
        return call(scenario, compose(scenario).dispatcher());
    }

    private Exchange call(Scenario scenario, McpRequestDispatcher dispatcher) throws Exception {
        return send(start(scenario, dispatcher), scenario);
    }

    /** Mounts {@code dispatcher} behind the real MCP router and an HTTP server on loopback. */
    private Started start(Scenario scenario, McpRequestDispatcher dispatcher) throws Exception {
        McpServerConfig config = scenario.config();
        McpRouterMount mount = new McpRouterMount(
                config,
                new McpServerConfigValidator(),
                dispatcher,
                Set.of(),
                new IdentityResolutionMiddleware(
                        Set.of(new AnonymousIdentityResolver()),
                        Optional.of(new DefaultSecurityClaimMapper()),
                        new SecurityEventEmitter(Set.of()),
                        scenario.securityRuntime(),
                        NO_OP_CONTEXT_HOLDER),
                httpConfig(),
                McpToolRegistry.build(Set.copyOf(scenario.tools())));
        Router router = Router.router(vertx);
        router.route().handler(new RequestContextLifecycle());
        router.route(config.mountPath()).subRouter(await(mount.createRouter(vertx)));
        HttpServer server =
                await(vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1"));
        servers.add(server);
        return new Started(server.actualPort());
    }

    /** Posts one {@code tools/call} for the scenario's tool and waits for its completion. */
    private Exchange send(Started started, Scenario scenario) throws Exception {
        HttpClient client = vertx.createHttpClient();
        clients.add(client);
        RequestOptions options = new RequestOptions()
                .setMethod(HttpMethod.POST)
                .setHost("127.0.0.1")
                .setPort(started.port())
                .setURI(REQUEST_PATH);
        byte[] body = toolsCallBody().encode().getBytes(UTF_8);
        CompletableFuture<Exchange> exchange = new CompletableFuture<>();
        client.request(options)
                .compose(outgoing -> {
                    outgoing.putHeader("content-type", "application/json");
                    outgoing.putHeader("MCP-Protocol-Version", PROTOCOL_VERSION);
                    outgoing.putHeader("Mcp-Method", "tools/call");
                    outgoing.putHeader("Mcp-Name", TOOL);
                    // Attach the body read to response() before end(), so no body buffer arrives unobserved.
                    Future<Exchange> result = outgoing.response()
                            .compose((HttpClientResponse response) -> response.body()
                                    .map(received -> {
                                        List<Map.Entry<String, String>> headers = new ArrayList<>();
                                        response.headers()
                                                .forEach(header ->
                                                        headers.add(Map.entry(header.getKey(), header.getValue())));
                                        return new Exchange(
                                                response.statusCode(),
                                                List.copyOf(headers),
                                                received.getBytes(),
                                                List.of());
                                    }));
                    outgoing.end(Buffer.buffer(body));
                    return result;
                })
                .onComplete(ar -> {
                    if (ar.succeeded()) {
                        exchange.complete(ar.result());
                    } else {
                        exchange.completeExceptionally(ar.cause());
                    }
                });
        Exchange answered = exchange.get(10, TimeUnit.SECONDS);
        RecordingObserver observer = scenario.observer();
        assertThat(observer.awaitCompletion()).as("the request completed").isTrue();
        return answered.withTerminals(observer.terminals());
    }

    /** One answered call: the HTTP status, the ordered response headers, the body and the terminal events. */
    private record Exchange(
            int status, List<Map.Entry<String, String>> headers, byte[] body, List<McpRequestTerminalEvent> terminals) {

        Exchange withTerminals(List<McpRequestTerminalEvent> observed) {
            return new Exchange(status, headers, body, List.copyOf(observed));
        }

        /** The one terminal tuple; fails unless exactly one terminal event was emitted. */
        Terminal terminal() {
            assertThat(terminals).as("terminal events").hasSize(1);
            return Terminal.of(terminals.getFirst());
        }

        Optional<String> header(String name) {
            return headers.stream()
                    .filter(header -> header.getKey().equalsIgnoreCase(name))
                    .map(Map.Entry::getValue)
                    .findFirst();
        }

        /** The last SSE {@code data:} message of the body, or the body itself when it is plain JSON. */
        JsonObject message() {
            return lastMessage(body);
        }
    }

    private static JsonObject lastMessage(byte[] body) {
        String text = new String(body, UTF_8);
        String last = null;
        for (String line : text.split("\n")) {
            if (line.startsWith("data: ")) {
                last = line.substring("data: ".length());
            }
        }
        return new JsonObject(last != null ? last : text);
    }

    /** The terminal tuple: outcome, error type, result type, HTTP status and JSON-RPC code. */
    record Terminal(
            McpOutcome outcome,
            McpErrorType errorType,
            McpResultType resultType,
            int status,
            @Nullable Integer code) {

        static Terminal of(McpRequestTerminalEvent event) {
            return new Terminal(
                    event.outcome(),
                    event.errorType(),
                    event.resultType(),
                    event.httpStatus(),
                    event.protocolErrorCode());
        }
    }

    private static JsonObject toolsCallBody() {
        return new JsonObject()
                .put("jsonrpc", "2.0")
                .put("id", 1)
                .put("method", "tools/call")
                .put(
                        "params",
                        new JsonObject()
                                .put(
                                        "_meta",
                                        new JsonObject()
                                                .put("io.modelcontextprotocol/protocolVersion", PROTOCOL_VERSION)
                                                .put("io.modelcontextprotocol/clientCapabilities", new JsonObject()))
                                .put("name", TOOL)
                                .put("arguments", new JsonObject()));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    // --- Settling harness ---

    /**
     * Fails the next read of the request's authorization summary once armed. Settling a result reads it first when
     * it builds the terminal event, before anything is written.
     */
    static final class SettlingTrap {
        private final AtomicReference<RuntimeException> armed = new AtomicReference<>();
        private volatile boolean fired;

        void arm(RuntimeException failure) {
            armed.set(failure);
        }

        void onRead(Object key) {
            if (AUTHORIZATION_KEY.equals(key)) {
                RuntimeException failure = armed.getAndSet(null);
                if (failure != null) {
                    fired = true;
                    throw failure;
                }
            }
        }

        boolean fired() {
            return fired;
        }
    }

    /** One call driven straight into the dispatcher against a mocked routing context. */
    private record MockedCall(HttpServerResponse response, RecordingObserver observer) {

        static MockedCall dispatch(
                Vertx vertx, McpRequestDispatcher dispatcher, RecordingObserver observer, SettlingTrap trap)
                throws Exception {
            HttpServerResponse response = mock(HttpServerResponse.class);
            RoutingContext context = mockRoutingContext(vertx.getOrCreateContext(), response, trap);
            new RequestContextLifecycle().handle(context);
            dispatcher.begin(context);
            dispatcher.dispatch(context);
            assertThat(observer.awaitCompletion()).as("the request completed").isTrue();
            return new MockedCall(response, observer);
        }

        void assertInternalError() {
            verify(response).setStatusCode(500);
            verify(response).putHeader("content-type", "text/event-stream");
            ArgumentCaptor<Buffer> body = ArgumentCaptor.forClass(Buffer.class);
            verify(response).end(body.capture());
            assertThat(lastMessage(body.getValue().getBytes()))
                    .isEqualTo(new JsonObject()
                            .put("jsonrpc", "2.0")
                            .put("id", 1)
                            .put(
                                    "error",
                                    new JsonObject()
                                            .put("code", INTERNAL_ERROR_CODE)
                                            .put("message", "Internal error")));
            assertThat(observer.terminals()).as("terminal events").hasSize(1);
            assertThat(Terminal.of(observer.terminals().getFirst())).isEqualTo(INTERNAL);
        }
    }

    private static RoutingContext mockRoutingContext(
            Context owningContext, HttpServerResponse response, SettlingTrap trap) {
        RoutingContext context = mock(RoutingContext.class);
        Vertx contextVertx = mock(Vertx.class);
        HttpServerRequest request = mock(HttpServerRequest.class);
        RequestBody requestBody = mock(RequestBody.class);
        Map<Object, Object> attributes = new HashMap<>();
        MultiMap requestHeaders = MultiMap.caseInsensitiveMultiMap();
        requestHeaders.set("MCP-Protocol-Version", PROTOCOL_VERSION);
        requestHeaders.set("Mcp-Method", "tools/call");
        requestHeaders.set("Mcp-Name", TOOL);

        when(context.vertx()).thenReturn(contextVertx);
        when(contextVertx.getOrCreateContext()).thenReturn(owningContext);
        when(context.request()).thenReturn(request);
        when(context.response()).thenReturn(response);
        when(context.body()).thenReturn(requestBody);
        when(requestBody.buffer())
                .thenReturn(Buffer.buffer(toolsCallBody().encode().getBytes(UTF_8)));
        when(request.headers()).thenReturn(requestHeaders);
        when(response.putHeader(anyString(), anyString())).thenReturn(response);
        when(response.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap());
        when(response.setStatusCode(anyInt())).thenReturn(response);
        when(response.end(any(Buffer.class))).thenReturn(Future.succeededFuture());
        when(response.end()).thenReturn(Future.succeededFuture());
        when(response.closeHandler(any())).thenReturn(response);
        when(response.exceptionHandler(any())).thenReturn(response);
        when(response.headWritten()).thenReturn(false);
        when(response.getStatusCode()).thenReturn(0);
        when(context.put(anyString(), any())).thenAnswer(invocation -> {
            attributes.put(invocation.getArgument(0), invocation.getArgument(1));
            return context;
        });
        when(context.get(anyString())).thenAnswer(invocation -> {
            Object key = invocation.getArgument(0);
            trap.onRead(key);
            return attributes.get(key);
        });
        return context;
    }

    // --- Tools ---

    /** A tool whose preparation and invocation are scripted by the case. */
    static final class ScriptedTool implements McpToolInvoker {
        @Nullable
        private final RuntimeException preparationFailure;

        private final Supplier<Future<McpToolResult<?>>> invocation;
        private final String inputSchema;

        @Nullable
        private final String outputSchema;

        private ScriptedTool(
                @Nullable RuntimeException preparationFailure,
                Supplier<Future<McpToolResult<?>>> invocation,
                String inputSchema,
                @Nullable String outputSchema) {
            this.preparationFailure = preparationFailure;
            this.invocation = invocation;
            this.inputSchema = inputSchema;
            this.outputSchema = outputSchema;
        }

        static ScriptedTool invoking(Supplier<Future<McpToolResult<?>>> invocation) {
            return new ScriptedTool(null, invocation, OBJECT_SCHEMA, null);
        }

        /** {@code invoke()} itself throws {@code failure}. */
        static ScriptedTool throwing(Throwable failure) {
            return invoking(() -> {
                throw sneaky(failure);
            });
        }

        /** {@code invoke()} returns a future failed with {@code failure}. */
        static ScriptedTool failing(Throwable failure) {
            return invoking(() -> Future.failedFuture(failure));
        }

        static ScriptedTool returning(McpToolResult<?> result) {
            return invoking(() -> Future.succeededFuture(result));
        }

        /** {@code prepare()} throws {@code failure}; {@code invoke()} is never reached. */
        static ScriptedTool failingPreparation(RuntimeException failure) {
            return new ScriptedTool(
                    failure, () -> Future.succeededFuture(McpToolResult.text("unused")), OBJECT_SCHEMA, null);
        }

        ScriptedTool withOutputSchema(String schema) {
            return new ScriptedTool(preparationFailure, invocation, inputSchema, schema);
        }

        ScriptedTool withInputSchema(String schema) {
            return new ScriptedTool(preparationFailure, invocation, schema, outputSchema);
        }

        @Override
        public McpToolDescriptor descriptor() {
            return new McpToolDescriptor(
                    TOOL,
                    null,
                    "failure translation fixture",
                    new McpToolAnnotations(true, false, true, false),
                    inputSchema,
                    outputSchema,
                    new McpToolAccess(McpAccessMode.PERMIT_ALL, List.of(), null));
        }

        @Override
        public McpPreparedToolCall prepare(Map<String, Object> arguments, McpCancellationSignal cancellation) {
            if (preparationFailure != null) {
                throw preparationFailure;
            }
            return new McpPreparedToolCall() {
                @Override
                public Map<String, Object> normalizedArguments() {
                    return Map.of();
                }

                @Override
                public Future<McpToolResult<?>> invoke() {
                    return invocation.get();
                }
            };
        }

        @SuppressWarnings("unchecked")
        private static <E extends Throwable> RuntimeException sneaky(Throwable failure) throws E {
            throw (E) failure;
        }
    }

    // --- Customizers and translators ---

    private record LambdaCustomizer(String orderKey, Consumer<McpExceptionMapper> body)
            implements McpExceptionMapperCustomizer {
        @Override
        public void customize(McpExceptionMapper mapper) {
            body.accept(mapper);
        }
    }

    /** Registers a translation of {@link IllegalStateException} to {@code message} at a chosen place in the order. */
    private record OrderedCustomizer(ExtensionPhase phase, int priority, String orderKey, String message)
            implements McpExceptionMapperCustomizer {
        @Override
        public void customize(McpExceptionMapper mapper) {
            mapper.on(IllegalStateException.class, e -> new McpToolErrorException(message));
        }
    }

    /** Throws a message that must never reach the log. */
    static final class ThrowingTranslator implements FailureTranslator<IllegalStateException> {
        private final AtomicInteger invocations = new AtomicInteger();

        @Override
        public Throwable translate(IllegalStateException throwable) {
            invocations.incrementAndGet();
            throw new IllegalArgumentException("leak 1234");
        }
    }

    /** Throws the given error, whose message must never reach the log. */
    static final class ErrorThrowingTranslator implements FailureTranslator<IllegalStateException> {
        private final AtomicInteger invocations = new AtomicInteger();
        private final Supplier<Error> error;

        ErrorThrowingTranslator(Supplier<Error> error) {
            this.error = error;
        }

        @Override
        public Throwable translate(IllegalStateException throwable) {
            invocations.incrementAndGet();
            throw error.get();
        }
    }

    /** Returns {@code null}. */
    static final class NullTranslator implements FailureTranslator<IllegalStateException> {
        private final AtomicInteger invocations = new AtomicInteger();

        @Override
        @Nullable
        public Throwable translate(IllegalStateException throwable) {
            invocations.incrementAndGet();
            return null;
        }
    }

    /** Records the context it is given and answers a fixed tool error. */
    static final class ContextCapturingTranslator implements ContextAwareFailureTranslator<IllegalStateException> {
        private final List<String> contexts = new CopyOnWriteArrayList<>();

        @Override
        public Throwable translate(IllegalStateException throwable, String context) {
            contexts.add(context);
            return new McpToolErrorException("Out of stock");
        }
    }

    /** Counts its invocations and answers a fixed tool error. */
    static final class CountingTranslator implements FailureTranslator<Throwable> {
        private final AtomicInteger invocations = new AtomicInteger();
        private final String message;

        CountingTranslator(String message) {
            this.message = message;
        }

        @Override
        public Throwable translate(Throwable throwable) {
            invocations.incrementAndGet();
            return new McpToolErrorException(message);
        }
    }

    /** An application exception the server does not recognize. */
    static final class AppFailure extends RuntimeException {
        AppFailure() {
            super("application detail");
        }
    }

    /** A subclass of {@link IllegalStateException}, to prove the nearest superclass translator wins. */
    static final class OutOfStockException extends IllegalStateException {
        OutOfStockException() {
            super("sku detail");
        }
    }

    /** Thrown while a result is settled. */
    static final class SettlingFailure extends RuntimeException {
        SettlingFailure() {
            super("settling detail");
        }
    }

    /** Thrown by a customizer at startup. */
    static final class CustomizerFailure extends RuntimeException {
        CustomizerFailure() {
            super("customizer detail");
        }
    }

    // --- Observation ---

    /** Records every terminal event and waits for the completion event. */
    static final class RecordingObserver implements McpRequestLifecycleObserver, McpRequestObservation {
        private final List<McpRequestTerminalEvent> terminals = new CopyOnWriteArrayList<>();
        private volatile CountDownLatch completed = new CountDownLatch(1);

        @Override
        public McpRequestObservation open(Instant startedAt) {
            return this;
        }

        @Override
        public void onTerminal(McpRequestTerminalObservation observation) {
            terminals.add(observation.event());
        }

        @Override
        public void onCompleted(McpRequestCompletedEvent event) {
            completed.countDown();
        }

        boolean awaitCompletion() throws InterruptedException {
            return completed.await(5, TimeUnit.SECONDS);
        }

        List<McpRequestTerminalEvent> terminals() {
            return List.copyOf(terminals);
        }

        void reset() {
            terminals.clear();
            completed = new CountDownLatch(1);
        }
    }

    /** Captures every event logged under {@code dev.vertique.mcp}, including debug, with its throwable chain. */
    private static final class LogCapture implements AutoCloseable {
        private final Logger logger;
        private final Level previousLevel;
        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        private LogCapture(Logger logger) {
            this.logger = logger;
            this.previousLevel = logger.getLevel();
            appender.setContext(logger.getLoggerContext());
            appender.start();
            logger.addAppender(appender);
            logger.setLevel(Level.DEBUG);
        }

        static LogCapture start() {
            return new LogCapture((Logger) org.slf4j.LoggerFactory.getLogger("dev.vertique.mcp"));
        }

        String text() {
            StringBuilder text = new StringBuilder();
            for (ILoggingEvent event : List.copyOf(appender.list)) {
                text.append(event.getLoggerName()).append(' ').append(event.getFormattedMessage());
                appendThrowable(text, event.getThrowableProxy(), 0);
                text.append('\n');
            }
            return text.toString();
        }

        private static void appendThrowable(StringBuilder text, @Nullable IThrowableProxy proxy, int depth) {
            if (proxy == null || depth > 16) {
                return;
            }
            text.append(' ').append(proxy.getClassName()).append(": ").append(proxy.getMessage());
            for (IThrowableProxy suppressed : proxy.getSuppressed()) {
                appendThrowable(text, suppressed, depth + 1);
            }
            appendThrowable(text, proxy.getCause(), depth + 1);
        }

        @Override
        public void close() {
            logger.detachAppender(appender);
            appender.stop();
            logger.setLevel(previousLevel);
        }
    }

    // --- Security ---

    static final class RecordingSecurityRuntime implements SecurityRuntime {
        @Nullable
        private volatile SecurityContext bound;

        @Override
        @Nullable
        public SecurityContext current() {
            return bound;
        }

        @Override
        public ContextHolder.Scope bindCurrent(SecurityContext context) {
            bound = context;
            return () -> {};
        }

        @Override
        public void clearCurrent() {
            bound = null;
        }

        @Override
        @Nullable
        public jakarta.ws.rs.core.SecurityContext toJaxRs(SecurityContext context, boolean secure) {
            return null;
        }
    }

    private record AnonymousIdentityResolver() implements SecurityIdentityResolver {
        @Override
        public Future<Optional<SecurityIdentity>> resolve(SecurityIdentityResolutionContext context) {
            return Future.succeededFuture(Optional.of(SecurityIdentity.anonymous()));
        }
    }

    private static final ContextHolder NO_OP_CONTEXT_HOLDER = new ContextHolder() {
        @Override
        public <T> Optional<T> current(Class<T> type) {
            return Optional.empty();
        }

        @Override
        public <T extends ContextValue> Scope bind(Class<T> type, T value) {
            return () -> {};
        }
    };
}
