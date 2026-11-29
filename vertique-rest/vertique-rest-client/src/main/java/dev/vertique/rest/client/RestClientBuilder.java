// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.client;

import dev.vertique.core.codegen.GeneratedCompanions;
import dev.vertique.core.failure.FailureTranslator;
import dev.vertique.core.json.JsonProfile;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.JsonProfileId;
import dev.vertique.core.json.JsonProfileRegistry;
import dev.vertique.core.validation.BeanValidator;
import dev.vertique.http.client.HttpClient;
import dev.vertique.http.client.HttpClientBuilder;
import dev.vertique.json.DefaultJsonProfileRegistry;
import dev.vertique.json.JsonConfig;
import dev.vertique.resilience.BackoffStrategy;
import dev.vertique.resilience.Resilience;
import dev.vertique.resilience.ResiliencePolicyRegistry;
import dev.vertique.resilience.annotation.CircuitBreaker;
import dev.vertique.rest.client.config.RestClientCircuitBreakerConfig;
import dev.vertique.rest.client.config.RestClientConfig;
import dev.vertique.rest.client.config.RestClientPoolConfig;
import dev.vertique.rest.client.config.RestClientRetryConfig;
import dev.vertique.rest.client.convert.ClientConversionContexts;
import dev.vertique.rest.client.exception.RestClientConfigurationException;
import dev.vertique.rest.client.exception.RestClientException;
import dev.vertique.rest.client.interceptor.RestClientContextCapturer;
import dev.vertique.rest.client.interceptor.RestClientInterceptor;
import dev.vertique.rest.client.interceptor.RestClientOperation;
import dev.vertique.rest.client.meta.ClientInterfaceScanner;
import dev.vertique.rest.client.meta.ClientMethodMeta;
import dev.vertique.rest.client.meta.ClientParamMeta;
import dev.vertique.rest.core.convert.ConversionContext;
import dev.vertique.rest.core.convert.ParamConversionResolver;
import dev.vertique.rest.core.convert.ParamConverterBinding;
import dev.vertique.rest.core.convert.ParamConverterRegistry;
import io.vertx.circuitbreaker.CircuitBreakerOptions;
import io.vertx.core.Expectation;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpResponseHead;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.client.WebClientOptions;
import jakarta.annotation.Nullable;
import jakarta.ws.rs.ext.ParamConverterProvider;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.slf4j.Slf4j;

/**
 * Fluent builder for creating declarative REST client proxies.
 *
 * <p>This is the primary API for constructing REST client proxies. Obtain an instance via
 * {@link RestClientBuilder#create(Vertx)} for standalone use, or via {@link RestClientFactory#builder()}
 * when using Dagger (which pre-seeds global interceptors and configuration):
 *
 * <pre>{@code
 * // Standalone
 * UserClient client = RestClientBuilder.create(vertx)
 *     .baseUrl("http://user-service:8080")
 *     .readTimeout(5, TimeUnit.SECONDS)
 *     .jsonProfileOverride(Jackson2JsonProfiles.of(JsonProfileId.of("custom"), customMapper))
 *     .register(new LoggingInterceptor())
 *     .build(UserClient.class);
 *
 * // Dagger-injected
 * UserClient client = factory.builder().
 * baseUrl("http://user-service:8080")
 *     .build(UserClient.class);
 * }</pre>
 *
 * <p>Each call to {@link #build(Class)} creates a fresh governed {@link WebClient} instance. Pool sharing
 * is explicit via passing the same {@link WebClientOptions} instance to multiple builders.
 *
 * <p>Circuit breaker priority (highest to lowest):
 * <ol>
 *   <li>External configuration (via {@link #config(RestClientConfig)})</li>
 *   <li>{@link CircuitBreaker} annotation on the interface</li>
 *   <li>Builder-level {@link #circuitBreaker(CircuitBreakerOptions)}</li>
 * </ol>
 * Method-level {@link CircuitBreaker} annotations are resolved per-invocation in the proxy.
 *
 * <p>WebClientOptions config priority (highest to lowest):
 * <ol>
 *   <li>External config {@code restClient.{name}.webClient.*} — merged on top of the builder-level options via
 *       Vert.x's built-in {@link io.vertx.ext.web.client.WebClientOptions#WebClientOptions(io.vertx.core.json.JsonObject)}
 *       constructor; individual fields can be selectively overridden without replacing the entire baseline</li>
 *   <li>Builder-level {@link #webClientOptions(WebClientOptions)}</li>
 * </ol>
 *
 * <p>Exception translation priority (last registered wins for a given type):
 * <ol>
 *   <li>Defaults pre-registered in {@link DefaultRestClientExceptionMapper}</li>
 *   <li>Per-client translators added via {@link #onFailure(Class, FailureTranslator)}</li>
 * </ol>
 */
@Slf4j
public final class RestClientBuilder {

    /**
     * Creates the unconfigured governed client builder for one built proxy. The REST builder applies
     * its settings and builds the client itself.
     */
    @FunctionalInterface
    interface HttpTransportFactory {
        HttpClientBuilder create(Vertx vertx);
    }

    // --- Static meta cache shared across all builder instances ---
    /** Documented default for {@code maxFailures} when a configured breaker block has no baseline. */
    private static final int DEFAULT_BREAKER_MAX_FAILURES = 5;

    /** Documented default for {@code resetTimeoutMs} when a configured breaker block has no baseline. */
    private static final long DEFAULT_BREAKER_RESET_TIMEOUT_MS = 10_000L;

    private static final ConcurrentHashMap<Class<?>, Map<Method, ClientMethodMeta>> META_CACHE =
            new ConcurrentHashMap<>();

    // --- Builder state ---

    private final Vertx vertx;
    private final ResiliencePolicyRegistry resiliencePolicyRegistry;
    private final HttpTransportFactory transportFactory;

    @Nullable
    private Resilience suppliedResilience;

    @Nullable
    private volatile Resilience ownedResilience;

    private volatile boolean closed;

    private final List<BuiltClientResources> builtClients = new CopyOnWriteArrayList<>();

    private final AtomicReference<io.vertx.core.Future<Void>> closeFuture = new AtomicReference<>();

    @Nullable
    private String baseUrl;

    private long readTimeoutMs = 30_000L;

    @Nullable
    private JsonProfileCodec jsonProfileOverride;

    @Nullable
    private BeanValidator beanValidator;

    @Nullable
    private WebClientOptions webClientOptions;

    @Nullable
    private PoolOptions poolOptions;

    private final Map<String, String> defaultHeaders = new LinkedHashMap<>();
    private final List<RestClientInterceptor> interceptors = new ArrayList<>();
    private final List<RestClientContextCapturer<?>> contextCapturers = new ArrayList<>();
    private RestClientExceptionMapper exceptionMapper = new DefaultRestClientExceptionMapper();

    @Nullable
    private Expectation<HttpResponseHead> defaultExpectation;

    @Nullable
    private CircuitBreakerOptions circuitBreakerOptions;

    @Nullable
    private RestClientConfig config;

    private Map<String, RestClientConfig> configIndex = Map.of();

    @Nullable
    private ConcurrentMap<String, NameClaim> clientNameBindings;

    private RestClientRetryPolicy retryPolicy = new DefaultRestClientRetryPolicy();
    private BackoffStrategy backoffStrategy = BackoffStrategy.exponential(500, 2.0, 30_000);
    private BeanParamAccessorRegistry beanParamAccessorRegistry = BeanParamAccessorRegistry.shared();

    @Nullable
    private JsonProfileId jsonProfile;

    @Nullable
    private JsonProfileRegistry jsonProfileRegistry;

    /**
     * Builder-private, lazily-created registry seeded only with the reserved {@code system},
     * {@code vertique} and {@code vertique-strict} profiles ({@code Set.of()} application profiles).
     * Built at most once per builder instance, and only when a reserved id must be resolved with no
     * {@link #jsonProfileRegistry} injected (the standalone-builder case). See
     * {@link #builderPrivateRegistry()}.
     */
    @Nullable
    private volatile DefaultJsonProfileRegistry builderPrivateRegistry;

    /**
     * The resolved {@code restClient.defaults.jsonProfile} id, or {@code null} when absent.
     * Seeded by {@link RestClientFactory#builder()} from the Dagger-provided
     * {@link dev.vertique.rest.client.config.RestClientDefaults} binding. Tier 5 in the precedence
     * chain.
     */
    @Nullable
    private String defaultsJsonProfileId;

    /**
     * The parsed global {@link JsonConfig} section, providing the {@code json.jsonProfile} default.
     * Injected by {@link RestClientFactory#builder()}. Tier 6 in the precedence chain.
     */
    @Nullable
    private JsonConfig jsonConfig;

    /**
     * An explicit {@link ParamConversionResolver} override for this client. When non-null, it is
     * used as the effective resolver directly (bypassing the accumulator lists). Set by
     * {@link RestClientFactory#builder()} from the Dagger-provided singleton, which includes all
     * application-registered {@link ParamConverterBinding}s and {@link ParamConverterProvider}s.
     * Also available for standalone use via {@link #paramConversionResolver(ParamConversionResolver)}.
     */
    @Nullable
    private ParamConversionResolver conversionResolverOverride;

    /**
     * Accumulates {@link ParamConverterBinding}s contributed via
     * {@link #paramConverterBinding(ParamConverterBinding)} for clients built without a
     * Dagger-provided resolver. Insertion order is preserved (iteration order matches registration
     * order) using a {@link LinkedHashSet} at build time.
     */
    private final List<ParamConverterBinding<?>> converterBindings = new ArrayList<>();

    /**
     * Accumulates JAX-RS {@link ParamConverterProvider}s contributed via
     * {@link #paramConverterProvider(ParamConverterProvider)} for clients built without a
     * Dagger-provided resolver. Insertion order is preserved at build time.
     */
    private final List<ParamConverterProvider> converterProviders = new ArrayList<>();

    /**
     * Creates a new builder for the given Vert.x instance. Use {@link #create(Vertx)} as a
     * more readable static factory alternative.
     *
     * <p>For Dagger-managed applications, prefer {@link RestClientFactory#builder()} which
     * pre-seeds global interceptors and configuration from the DI container.
     *
     * @param vertx the Vert.x instance used to create the underlying governed WebClient
     */
    public RestClientBuilder(Vertx vertx) {
        this(vertx, ResiliencePolicyRegistry.empty(), HttpClientBuilder::create);
    }

    RestClientBuilder(Vertx vertx, ResiliencePolicyRegistry resiliencePolicyRegistry) {
        this(vertx, resiliencePolicyRegistry, HttpClientBuilder::create);
    }

    RestClientBuilder(
            Vertx vertx, ResiliencePolicyRegistry resiliencePolicyRegistry, HttpTransportFactory transportFactory) {
        this.vertx = vertx;
        this.resiliencePolicyRegistry = java.util.Objects.requireNonNull(resiliencePolicyRegistry, "registry");
        this.transportFactory = java.util.Objects.requireNonNull(transportFactory, "transportFactory");
    }

    RestClientBuilder suppliedResilience(@Nullable Resilience resilience) {
        this.suppliedResilience = resilience;
        return this;
    }

    // --- Static factory ---

    /**
     * Creates a new builder for the given Vert.x instance. Equivalent to
     * {@code new RestClientBuilder(vertx)} but more readable in fluent chains.
     *
     * <p>For Dagger-managed applications, prefer {@link RestClientFactory#builder()} which
     * pre-seeds global interceptors and configuration from the DI container.
     *
     * @param vertx the Vert.x instance used to create the underlying governed WebClient
     * @return a new builder instance
     */
    public static RestClientBuilder create(Vertx vertx) {
        return new RestClientBuilder(vertx);
    }

    /** Creates a non-owning builder backed by an existing application resilience runtime. */
    public static RestClientBuilder create(Vertx vertx, Resilience resilience) {
        java.util.Objects.requireNonNull(resilience, "resilience");
        RestClientBuilder builder = new RestClientBuilder(vertx);
        builder.suppliedResilience = resilience;
        return builder;
    }

    // --- Fluent setters ---

    /**
     * Sets the base URL for all requests made through this client (e.g.
     * {@code http://user-service:8080}). Overrides any default URL from the
     * {@link RestClient#value()} annotation.
     *
     * @param baseUrl the base URL, must not be blank
     * @return this builder
     */
    public RestClientBuilder baseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
        return this;
    }

    /**
     * Sets the per-request read timeout, converting the given duration to milliseconds.
     * Overrides the default of 30 seconds.
     *
     * @param timeout the timeout duration; must be positive
     * @param unit the time unit for {@code timeout}
     * @return this builder
     */
    public RestClientBuilder readTimeout(long timeout, TimeUnit unit) {
        this.readTimeoutMs = unit.toMillis(timeout);
        return this;
    }

    /**
     * Sets an explicit {@link JsonProfileCodec} that encodes requests and decodes responses for this
     * client. It is the highest-precedence tier: it wins over the {@code restClient.<name>.jsonProfile}
     * setting, {@link #jsonProfile(JsonProfileId)}, the interface-level {@link JsonProfile}
     * annotation and the defaults, and the {@link JsonProfileRegistry} is never consulted. When not
     * set, the effective JSON profile is resolved through a {@link JsonProfileRegistry} instead
     * (see {@link #resolveEffectiveProfile}).
     *
     * @param profile the profile to use
     * @return this builder
     */
    public RestClientBuilder jsonProfileOverride(JsonProfileCodec profile) {
        this.jsonProfileOverride = profile;
        return this;
    }

    /**
     * Sets a {@link BeanValidator} to validate response objects after deserialization. When not
     * set, no validation is performed.
     *
     * @param validator the BeanValidator to use
     * @return this builder
     */
    public RestClientBuilder beanValidator(BeanValidator validator) {
        this.beanValidator = validator;
        return this;
    }

    /**
     * Sets the Vert.x {@link WebClientOptions} for connection configuration (TLS, connect
     * timeout, keep-alive, etc.). A fresh governed {@link WebClient} is created per {@link #build(Class)}
     * call using these options.
     *
     * @param options the WebClientOptions to use
     * @return this builder
     */
    public RestClientBuilder webClientOptions(WebClientOptions options) {
        this.webClientOptions = options;
        return this;
    }

    /**
     * Sets the {@link PoolOptions} for HTTP connection pool sizing. Applied on top of the
     * {@link WebClientOptions} when building the governed WebClient.
     *
     * @param options the PoolOptions to use
     * @return this builder
     */
    public RestClientBuilder poolOptions(PoolOptions options) {
        this.poolOptions = options;
        return this;
    }

    /**
     * Adds a default header to every request. Multiple calls with the same name overwrite the
     * previous value.
     *
     * @param name the header name
     * @param value the header value
     * @return this builder
     */
    public RestClientBuilder defaultHeader(String name, String value) {
        this.defaultHeaders.put(name, value);
        return this;
    }

    /**
     * Registers an interceptor. Interceptors are applied in ascending
     * {@link RestClientInterceptor#priority()} order.
     *
     * @param interceptor the interceptor to register
     * @return this builder
     */
    public RestClientBuilder register(RestClientInterceptor interceptor) {
        this.interceptors.add(interceptor);
        return this;
    }

    /**
     * Registers a system-owned {@link RestClientContextCapturer}. Capturers are invoked by the dispatcher
     * once at request entry (before application interceptors) and observe each physical attempt with the
     * captured value — applied in {@link dev.vertique.core.extension.OrderedExtension} order.
     *
     * @param capturer the context capturer to register
     * @return this builder
     */
    public RestClientBuilder registerCapturer(RestClientContextCapturer<?> capturer) {
        this.contextCapturers.add(capturer);
        return this;
    }

    /**
     * Replaces the exception mapper used to translate transport and HTTP exceptions. The given
     * mapper takes full responsibility for all exception translation; any translators previously
     * registered via {@link #onFailure(Class, FailureTranslator)} are discarded.
     *
     * <p>Use this method when you need a completely custom translation strategy. For adding
     * individual translators on top of the defaults, prefer {@link #onFailure(Class, FailureTranslator)}.
     *
     * @param mapper the exception mapper to use; must not be {@code null}
     * @return this builder
     */
    public RestClientBuilder exceptionMapper(RestClientExceptionMapper mapper) {
        this.exceptionMapper = mapper;
        return this;
    }

    /**
     * Registers a failure translator for the given exception type on the current
     * {@link RestClientExceptionMapper}. When the proxy encounters a {@link Throwable} of this type
     * (or a subtype), the translator is invoked to convert it before the failure is propagated.
     *
     * <p>Translators added here override any existing translation for the same type (including
     * defaults from {@link DefaultRestClientExceptionMapper}).
     *
     * @param <T> the exception type
     * @param type the exception class to translate
     * @param translator the translator function
     * @return this builder
     */
    public <T extends Throwable> RestClientBuilder onFailure(Class<T> type, FailureTranslator<T> translator) {
        this.exceptionMapper.on(type, translator);
        return this;
    }

    /**
     * Sets the default response {@link Expectation} applied to all methods that do not have a
     * method-level {@link ExpectedStatus} annotation.
     *
     * <p>The expectation is checked in addition to the 2xx status rule, not instead of it: a response
     * succeeds only when its status is 2xx and the expectation accepts it, so
     * {@code expecting(HttpResponseExpectation.JSON)} still fails a 500. A response either check
     * rejects fails with a {@link dev.vertique.rest.client.exception.RestClientResponseException}
     * whose cause is the expectation's failure. To accept a non-2xx status, list it on the method with
     * {@link ExpectedStatus}, which replaces this default.
     *
     * @param expectation the default expectation
     * @return this builder
     */
    public RestClientBuilder expecting(Expectation<HttpResponseHead> expectation) {
        this.defaultExpectation = expectation;
        return this;
    }

    /**
     * Sets the circuit breaker options as the builder-level baseline. These options are overridden
     * by interface-level {@link CircuitBreaker} annotations and external configuration.
     *
     * @param options the circuit breaker options
     * @return this builder
     */
    public RestClientBuilder circuitBreaker(CircuitBreakerOptions options) {
        this.circuitBreakerOptions = options;
        return this;
    }

    /**
     * Sets the builder-level {@link RestClientRetryPolicy} used when a method's {@code @Retry}
     * annotation has no {@code retryOn} filter. Defaults to {@link DefaultRestClientRetryPolicy}.
     *
     * @param policy the retry policy; must not be {@code null}
     * @return this builder
     */
    public RestClientBuilder retryPolicy(RestClientRetryPolicy policy) {
        this.retryPolicy = policy;
        return this;
    }

    /**
     * Sets the {@link BackoffStrategy} of the client-level retry that a
     * {@code restClient.{name}.retry} config block enables. It is not consulted for a method
     * that carries {@code @Retry}. Defaults to exponential backoff ({@code 500ms, ×2, max 30s}).
     *
     * @param strategy the backoff strategy; must not be {@code null}
     * @return this builder
     */
    public RestClientBuilder backoffStrategy(BackoffStrategy strategy) {
        this.backoffStrategy = strategy;
        return this;
    }

    /**
     * Sets a custom {@link BeanParamAccessorRegistry} for bean-param field resolution.
     * Defaults to {@link BeanParamAccessorRegistry#shared()} so the process-wide generated-
     * accessor cache is shared across all clients.
     *
     * <p>Override only in tests that need a fresh cache or a custom fallback.
     *
     * @param registry the registry to use; must not be {@code null}
     * @return this builder
     */
    public RestClientBuilder beanParamAccessorRegistry(BeanParamAccessorRegistry registry) {
        this.beanParamAccessorRegistry = registry;
        return this;
    }

    /**
     * Selects a named JSON mapper profile for this client by its {@link JsonProfileId}.
     *
     * <p>The profile is resolved at {@link #build(Class)} time from the injected
     * {@link JsonProfileRegistry}. This method sits below the {@code restClient.<name>.jsonProfile}
     * setting, which overrides it; an explicit {@link #jsonProfileOverride(JsonProfileCodec)} wins over
     * both.
     *
     * <p>Precedence at build time (highest to lowest): {@link #jsonProfileOverride(JsonProfileCodec)}
     * &gt; config {@code restClient.&lt;name&gt;.jsonProfile} &gt; this builder-level profile &gt;
     * interface-level {@link JsonProfile} annotation &gt; {@code restClient.defaults.jsonProfile}
     * boundary default &gt; global {@code json.jsonProfile} &gt; the reserved {@code vertique} floor.
     *
     * <p>Passing {@code null} clears any builder-level selection; the effective profile then falls
     * through to the config {@code jsonProfile}, the interface-level {@link JsonProfile} annotation,
     * the {@code restClient.defaults.jsonProfile} boundary default, the global
     * {@code json.jsonProfile}, and finally the reserved {@code vertique} floor (per the precedence
     * above). Every resolved id, {@code vertique} included, is resolved through a
     * {@link JsonProfileRegistry} — the injected one, or a builder-private seeded registry for
     * a reserved id when none is injected.
     *
     * @param profileId the profile to select, or {@code null} to clear the builder-level selection
     * @return this builder
     */
    public RestClientBuilder jsonProfile(JsonProfileId profileId) {
        this.jsonProfile = profileId;
        return this;
    }

    /**
     * Returns the builder-level {@link JsonProfileId}, or {@code null} if none has been set.
     * Package-private for test inspection.
     *
     * @return the current builder-level profile id, or {@code null}
     */
    @Nullable
    JsonProfileId jsonProfileId() {
        return jsonProfile;
    }

    /**
     * Seeds the {@link JsonProfileRegistry} so {@link #build(Class)} can resolve a named
     * profile id to a {@link JsonProfileCodec}.
     *
     * <p>Called by {@link RestClientFactory#builder()} alongside the other seed methods
     * ({@link #configIndex(Map)}, etc.). A standalone {@code new RestClientBuilder(vertx)} leaves
     * this {@code null}; the precedence-resolution logic handles the null case.
     *
     * @param registry the registry to use; {@code null} is accepted (standalone builder case)
     * @return this builder
     */
    RestClientBuilder jsonProfileRegistry(@Nullable JsonProfileRegistry registry) {
        this.jsonProfileRegistry = registry;
        return this;
    }

    /**
     * Seeds the resolved {@code restClient.defaults.jsonProfile} id (tier 5 in the precedence chain).
     * Called by {@link RestClientFactory#builder()} after parsing the reserved {@code defaults}
     * sub-object from the root config. A {@code null}/blank id means no boundary-level default is
     * configured; resolution falls through to the global {@code json.jsonProfile} tier or the
     * {@code vertique} floor.
     *
     * @param defaultsJsonProfileId the resolved defaults profile id, or {@code null}
     * @return this builder
     */
    RestClientBuilder defaultsJsonProfileId(@Nullable String defaultsJsonProfileId) {
        this.defaultsJsonProfileId = defaultsJsonProfileId;
        return this;
    }

    /**
     * Seeds the parsed {@link JsonConfig} (tier 6 in the precedence chain, the global
     * {@code json.jsonProfile} default). Called by {@link RestClientFactory#builder()} from the
     * Dagger-provided {@link JsonConfig} binding. A {@code null} config or a {@code null}/blank
     * {@link JsonConfig#jsonProfile()} means no global default; resolution falls through to
     * {@link JsonConfig#defaults()}'s {@code vertique} floor.
     *
     * @param jsonConfig the parsed global JSON config, or {@code null}
     * @return this builder
     */
    RestClientBuilder jsonConfig(@Nullable JsonConfig jsonConfig) {
        this.jsonConfig = jsonConfig;
        return this;
    }

    /**
     * Sets an explicit {@link ParamConversionResolver} to use for outbound parameter serialization.
     *
     * <p>When set, this resolver is used directly for all path/query/header/cookie parameter
     * conversions, bypassing any bindings or providers added via
     * {@link #paramConverterBinding(ParamConverterBinding)} or
     * {@link #paramConverterProvider(ParamConverterProvider)}.
     *
     * <p>Called by {@link RestClientFactory#builder()} with the Dagger-provided singleton resolver,
     * which already incorporates all application-registered converters. In standalone use
     * (without Dagger), callers can supply a custom resolver directly.
     *
     * @param resolver the resolver to use; {@code null} clears any previously set override
     * @return this builder
     */
    public RestClientBuilder paramConversionResolver(@Nullable ParamConversionResolver resolver) {
        this.conversionResolverOverride = resolver;
        return this;
    }

    /**
     * Adds a typed {@link ParamConverterBinding} for outbound parameter serialization.
     *
     * <p>When no explicit {@link #paramConversionResolver(ParamConversionResolver)} override is
     * set, the accumulated bindings are used to construct the resolver at {@link #build(Class)} time
     * via {@link ParamConverterRegistry#of(java.util.Set)}.
     *
     * <p>Has no effect when an explicit resolver override is present (the override wins).
     *
     * @param <T> the parameter type
     * @param binding the type-keyed converter binding
     * @return this builder
     */
    public <T> RestClientBuilder paramConverterBinding(ParamConverterBinding<T> binding) {
        this.converterBindings.add(binding);
        return this;
    }

    /**
     * Adds a JAX-RS {@link ParamConverterProvider} for outbound parameter serialization.
     *
     * <p>When no explicit {@link #paramConversionResolver(ParamConversionResolver)} override is
     * set, the accumulated providers are used to construct the resolver at {@link #build(Class)} time
     * alongside any accumulated {@link #paramConverterBinding(ParamConverterBinding) bindings}.
     *
     * <p>Has no effect when an explicit resolver override is present (the override wins).
     *
     * @param provider the JAX-RS param converter provider
     * @return this builder
     */
    public RestClientBuilder paramConverterProvider(ParamConverterProvider provider) {
        this.converterProviders.add(provider);
        return this;
    }

    /**
     * Provides the typed, validated external configuration for this client's runtime overrides.
     *
     * <p>The config is the {@link RestClientConfig} parsed at the {@code RestClientModule} provider
     * boundary from the {@code restClient.{name}} section and resolved for this client by name. Its
     * fields override the builder-level baselines when present (see the class javadoc for the
     * per-concern priority). Passing the config for a different client name is a no-op for this
     * client's effective values beyond what the config carries.
     *
     * @param config the typed per-client configuration, or {@code null} for no external overrides
     * @return this builder
     */
    public RestClientBuilder config(@Nullable RestClientConfig config) {
        this.config = config;
        return this;
    }

    /**
     * Seeds the full {@code name -> RestClientConfig} index so {@link #build(Class)} can resolve the
     * per-client config by the client's resolved name. Used by {@link RestClientFactory#builder()} to
     * pre-seed every builder from the DI-parsed index. An explicit {@link #config(RestClientConfig)}
     * always takes precedence over a name lookup in this index.
     *
     * @param configIndex the immutable client-name → config index; {@code null} is treated as empty
     * @return this builder
     */
    RestClientBuilder configIndex(@Nullable Map<String, RestClientConfig> configIndex) {
        this.configIndex = configIndex != null ? configIndex : Map.of();
        return this;
    }

    /**
     * Seeds the registry that records which client interface owns each resolved client name, so
     * {@link #build(Class)} can refuse a second, different interface that resolves to the same name.
     * Used by {@link RestClientFactory#builder()} to share one registry across every builder it
     * creates; a standalone builder has no registry and performs no cross-build check.
     *
     * @param clientNameBindings the shared resolved-name → first-claim registry
     * @return this builder
     */
    RestClientBuilder clientNameBindings(ConcurrentMap<String, NameClaim> clientNameBindings) {
        this.clientNameBindings = clientNameBindings;
        return this;
    }

    // --- Terminal operation ---

    /**
     * Builds and returns a typed proxy implementing {@code clientInterface}.
     *
     * <p>Build steps:
     * <ol>
     *   <li>Resolve client name from {@link RestClient#name()} or interface simple name</li>
     *   <li>Snapshot builder state into local effective variables</li>
     *   <li>Apply external config overrides to local variables (NOT builder fields) — builder
     *       state is never mutated, so the builder can safely be reused</li>
     *   <li>Resolve base URL from effective value or {@link RestClient#value()} annotation;
     *       fail fast if still blank</li>
     *   <li>Scan interface metadata (cached per JVM lifetime)</li>
     *   <li>Create a fresh governed {@link WebClient}</li>
     *   <li>Resolve circuit breaker: builder-level → annotation override → external config
     *       override</li>
     *   <li>Return the generated {@code {Client}_RestClientProxy} static proxy when one is present on
     *       the classpath (resolved via {@link dev.vertique.core.codegen.GeneratedCompanions}); otherwise
     *       fall back to a JDK dynamic proxy backed by {@link RestClientProxy}</li>
     * </ol>
     *
     * @param <T> the client interface type
     * @param clientInterface the JAX-RS-annotated interface to proxy; must be an interface
     * @return a ready-to-use proxy instance
     * @throws IllegalArgumentException if no base URL can be resolved or the interface is not
     *     annotated with JAX-RS HTTP verb annotations
     * @throws RestClientException if external config values fail validation
     * @throws RestClientConfigurationException if a factory-created builder resolves a client name that
     *     a different interface already holds and at least one of them derived it from its simple name
     */
    @SuppressWarnings("unchecked")
    public <T> T build(Class<T> clientInterface) {
        if (closed) {
            throw new IllegalStateException("REST client builder is closed");
        }
        if (clientInterface == null) {
            throw new IllegalArgumentException("Client interface must not be null");
        }
        if (!clientInterface.isInterface()) {
            throw new IllegalArgumentException("REST client type must be an interface: " + clientInterface.getName());
        }

        String clientName = resolveClientName(clientInterface);
        claimClientName(clientName, clientInterface);

        // Resolve the per-client typed config: an explicitly-set config() wins; otherwise look it up
        // by the resolved client name in the seeded index (RestClientFactory.builder()).
        RestClientConfig effectiveConfig = this.config != null ? this.config : this.configIndex.get(clientName);

        // --- Snapshot builder state into local effective variables ---
        // External config overrides are applied to the local vars only; builder fields
        // are never mutated so the builder can be reused across multiple build() calls.
        String effectiveBaseUrl = this.baseUrl;
        long effectiveReadTimeoutMs = this.readTimeoutMs;
        WebClientOptions effectiveWebClientOptions = this.webClientOptions;
        PoolOptions effectivePoolOptions = this.poolOptions;
        RestClientRetryPolicy effectiveRetryPolicy = this.retryPolicy;
        BackoffStrategy effectiveBackoffStrategy = this.backoffStrategy;

        // --- Level 1: Start with builder-level circuit breaker (lowest priority) ---
        CircuitBreakerOptions effectiveCb = this.circuitBreakerOptions;

        // --- Level 2: Interface annotation overrides builder-level ---
        CircuitBreaker cbAnn = clientInterface.getAnnotation(CircuitBreaker.class);
        if (cbAnn != null) {
            effectiveCb = new CircuitBreakerOptions()
                    .setTimeout(cbAnn.timeoutMs())
                    .setMaxFailures(cbAnn.maxFailures())
                    .setResetTimeout(cbAnn.resetTimeoutMs());
        }

        // --- Level 3: External config overrides everything (highest priority) ---
        // The config is the typed, validated RestClientConfig parsed at the module boundary; all
        // bounds/positivity/loadability checks already fired at parse time, so this block only
        // applies present values. Each null field means "not overridden".
        if (effectiveConfig != null) {
            // Override baseUrl
            if (effectiveConfig.baseUrl() != null && !effectiveConfig.baseUrl().isBlank()) {
                effectiveBaseUrl = effectiveConfig.baseUrl();
            }

            // Override readTimeoutMs (validated > 0 at parse time)
            if (effectiveConfig.readTimeoutMs() != null) {
                effectiveReadTimeoutMs = effectiveConfig.readTimeoutMs();
            }

            // Override circuitBreaker (individual field overrides, not a full replacement)
            RestClientCircuitBreakerConfig cbConfig = effectiveConfig.circuitBreaker();
            if (cbConfig != null) {
                effectiveCb = applyCircuitBreakerConfig(effectiveCb, cbConfig);
            }

            // Override pool
            RestClientPoolConfig poolConfig = effectiveConfig.pool();
            if (poolConfig != null) {
                // Copy before applying overrides so a caller-supplied options object is never mutated.
                PoolOptions opts =
                        effectivePoolOptions != null ? new PoolOptions(effectivePoolOptions) : new PoolOptions();
                if (poolConfig.http1MaxSize() != null) {
                    opts.setHttp1MaxSize(poolConfig.http1MaxSize());
                }
                if (poolConfig.http2MaxSize() != null) {
                    opts.setHttp2MaxSize(poolConfig.http2MaxSize());
                }
                if (poolConfig.maxWaitQueueSize() != null) {
                    opts.setMaxWaitQueueSize(poolConfig.maxWaitQueueSize());
                }
                if (poolConfig.eventLoopSize() != null) {
                    opts.setEventLoopSize(poolConfig.eventLoopSize());
                }
                if (poolConfig.cleanerPeriodMs() != null) {
                    opts.setCleanerPeriod(poolConfig.cleanerPeriodMs());
                }
                if (poolConfig.maxLifetimeSeconds() != null) {
                    opts.setMaxLifetime(poolConfig.maxLifetimeSeconds());
                    opts.setMaxLifetimeUnit(java.util.concurrent.TimeUnit.SECONDS);
                }
                effectivePoolOptions = opts;
            }

            // Override webClient options. The bag is already normalized to Vert.x-native field names
            // at parse time (RestClientConfig.normalizeWebClientKeys), so it merges on top of the
            // builder-level options directly. Non-duration fields (ssl, verifyHost, keepAlive, etc.)
            // pass through unchanged.
            JsonObject webClientConfig = effectiveConfig.webClient();
            if (webClientConfig != null) {
                effectiveWebClientOptions = applyWebClientConfig(effectiveWebClientOptions, webClientConfig);
            }

            // Override retry config. The FQCN was validated loadable + assignable at parse time, so
            // instantiation here only fails
            // on a no-arg-constructor problem, which is surfaced as a RestClientException.
            RestClientRetryConfig retryConfig = effectiveConfig.retry();
            if (retryConfig != null
                    && retryConfig.backoffStrategy() != null
                    && !retryConfig.backoffStrategy().isBlank()) {
                String backoffFqcn = retryConfig.backoffStrategy();
                try {
                    Class<?> cls = Class.forName(backoffFqcn);
                    effectiveBackoffStrategy =
                            (BackoffStrategy) cls.getDeclaredConstructor().newInstance();
                } catch (Exception e) {
                    throw new RestClientException(
                            "Failed to instantiate backoffStrategy '" + backoffFqcn + "' for client '" + clientName
                                    + "'",
                            e);
                }
            }
        }

        // Scan interface metadata first — needed to check if all methods use @Url and to
        // validate that each convertible parameter has a resolvable converter.
        Map<Method, ClientMethodMeta> methodMetas =
                META_CACHE.computeIfAbsent(clientInterface, ClientInterfaceScanner::scan);

        // A declaration overridden by another method of the client shares that method's descriptor, so
        // each operation is visited once.
        List<ClientMethodMeta> operations =
                methodMetas.values().stream().distinct().toList();

        // --- Capturer operation validation ---
        // Each system capturer vets every operation before anything is built, so a configuration
        // error it detects (e.g. an unknown audit policy id) fails startup instead of surfacing on a
        // later attempt. An exception propagates out of build().
        List<RestClientContextCapturer<?>> sortedContextCapturers = sortedCapturers(List.copyOf(contextCapturers));
        for (ClientMethodMeta method : operations) {
            RestClientOperation operation =
                    new RestClientOperation(clientInterface, clientName, method.methodMetadata());
            for (RestClientContextCapturer<?> capturer : sortedContextCapturers) {
                capturer.validateOperation(operation);
            }
        }

        // --- Compute effective ParamConversionResolver ---
        // If an override was set (either by RestClientFactory.builder() seeding the Dagger singleton
        // or by an explicit builder.paramConversionResolver() call), use it as-is. Otherwise build
        // one from the accumulated bindings + providers, preserving insertion order.
        ParamConversionResolver effectiveResolver = this.conversionResolverOverride != null
                ? this.conversionResolverOverride
                : ParamConversionResolver.of(
                        ParamConverterRegistry.of(new LinkedHashSet<>(converterBindings)),
                        new LinkedHashSet<>(converterProviders));

        // --- Build-time converter validation ---
        // For each method, probe each conversion-applicable param (PATH, QUERY, HEADER, COOKIE)
        // to ensure the effective resolver can serialize it. Fail fast at build time rather than at
        // first invocation.
        for (ClientMethodMeta method : operations) {
            for (ClientParamMeta param : method.params()) {
                ClientParamMeta.ParamSource src = param.source();
                if (src == ClientParamMeta.ParamSource.PATH
                        || src == ClientParamMeta.ParamSource.QUERY
                        || src == ClientParamMeta.ParamSource.HEADER
                        || src == ClientParamMeta.ParamSource.COOKIE) {
                    // Scalar param: validate the param type itself.
                    validateConvertible(effectiveResolver, clientName, method, param, "param");
                } else if (src == ClientParamMeta.ParamSource.BEAN_PARAM) {
                    // Bean param: validate each nested conversion-applicable field.
                    for (ClientParamMeta field : param.beanFields()) {
                        ClientParamMeta.ParamSource fsrc = field.source();
                        if (fsrc == ClientParamMeta.ParamSource.PATH
                                || fsrc == ClientParamMeta.ParamSource.QUERY
                                || fsrc == ClientParamMeta.ParamSource.HEADER
                                || fsrc == ClientParamMeta.ParamSource.COOKIE) {
                            validateConvertible(effectiveResolver, clientName, method, field, "bean-param field");
                        }
                    }
                }
            }
        }

        // Skip base URL validation when ALL methods use @Url (empty interfaces must not bypass)
        boolean allMethodsUseUrl =
                !methodMetas.isEmpty() && methodMetas.values().stream().allMatch(ClientMethodMeta::hasUrlParam);

        // --- Resolve base URL ---
        String resolvedBaseUrl = resolveBaseUrl(clientInterface, effectiveBaseUrl);
        if (!allMethodsUseUrl && resolvedBaseUrl.isBlank()) {
            throw new IllegalArgumentException("No base URL configured for REST client '"
                    + clientName
                    + "'. Set it via builder.baseUrl(...), @RestClient(value = \"...\"), or external config.");
        }

        // Effective profile resolved by JSON-profile precedence:
        // jsonProfileOverride > config jsonProfile > builder jsonProfile > @JsonProfile > vertique.
        JsonProfileCodec effectiveProfile = resolveEffectiveProfile(effectiveConfig, clientInterface, clientName);

        log.debug(
                "Building REST client proxy for {} with baseUrl={}", clientInterface.getSimpleName(), resolvedBaseUrl);

        // Build shared pipeline components
        io.vertx.core.MultiMap cachedDefaultHeaders = io.vertx.core.MultiMap.caseInsensitiveMultiMap();
        defaultHeaders.forEach(cachedDefaultHeaders::set);

        HttpClient httpClient = null;
        Resilience runtime = null;
        RestClientResiliencePipelineFactory resilienceFactory = null;
        T builtProxy;
        try {
            // Build the governed client: one per built proxy, from the effective options. The client adds
            // no timer, body bound, egress policy or credentials of its own, and its only header
            // check is rejecting a header name or value that holds CR, LF or NUL; the per-method pipeline
            // and the REST interceptors own the other concerns. It is created inside the
            // try so that a failure of anything built after it closes it.
            httpClient = buildHttpClient(effectiveWebClientOptions, effectivePoolOptions);
            RestClientInterceptorChain interceptorChain =
                    new RestClientInterceptorChain(clientName, sortedByPriority(List.copyOf(interceptors)));
            runtime = resilienceRuntime();
            resilienceFactory = new RestClientResiliencePipelineFactory(
                    runtime,
                    clientName,
                    clientInterface,
                    effectiveReadTimeoutMs,
                    effectiveRetryPolicy,
                    effectiveBackoffStrategy,
                    effectiveConfig,
                    effectiveCb,
                    methodMetas,
                    resiliencePolicyRegistry);

            RestClientDispatcher dispatcher = new DefaultRestClientDispatcher(
                    httpClient,
                    resolvedBaseUrl,
                    cachedDefaultHeaders,
                    interceptorChain,
                    exceptionMapper,
                    effectiveProfile,
                    defaultExpectation,
                    resilienceFactory,
                    beanValidator,
                    clientName,
                    clientInterface,
                    sortedContextCapturers,
                    effectiveResolver);

            // --- Try generated proxy first, fall back to JDK reflective proxy ---
            // GeneratedCompanions.instantiate uses GeneratedNames.companionFqn (origin package,
            // '$' → '_') so nested clients (Outer$Inner) resolve to Outer_Inner_RestClientProxy,
            // matching exactly what the annotation processor emits. Catches both
            // ReflectiveOperationException and LinkageError (static-initialiser failures).
            builtProxy = GeneratedCompanions.instantiate(
                            clientInterface,
                            "_RestClientProxy",
                            new Class<?>[] {RestClientDispatcher.class, BeanParamAccessorRegistry.class, Map.class},
                            new Object[] {dispatcher, beanParamAccessorRegistry, methodMetas},
                            (fqn, e) -> new RestClientConfigurationException(
                                    "Generated proxy %s present but failed to instantiate".formatted(fqn), e))
                    .map(proxy -> {
                        log.debug("Using generated static proxy for {}", clientInterface.getSimpleName());
                        return proxy;
                    })
                    .orElseGet(() -> {
                        log.debug(
                                "Generated proxy not found; falling back to JDK reflective proxy for {}",
                                clientInterface.getSimpleName());
                        RestClientProxy handler = new RestClientProxy(
                                dispatcher,
                                methodMetas,
                                effectiveProfile,
                                beanParamAccessorRegistry,
                                clientName,
                                effectiveResolver);
                        return (T) Proxy.newProxyInstance(
                                clientInterface.getClassLoader(), new Class<?>[] {clientInterface}, handler);
                    });
        } catch (RuntimeException | Error failure) {
            if (resilienceFactory != null) {
                resilienceFactory.close();
            }
            if (httpClient != null) {
                httpClient.close();
            }
            if (runtime != null && suppliedResilience == null) {
                runtime.close();
            }
            throw failure;
        }
        builtClients.add(new BuiltClientResources(resilienceFactory, httpClient));
        return builtProxy;
    }

    /** Closes this builder's client contexts and WebClients, then any runtime it owns. */
    public io.vertx.core.Future<Void> close() {
        io.vertx.core.Future<Void> existing = closeFuture.get();
        if (existing != null) {
            return existing;
        }
        synchronized (this) {
            existing = closeFuture.get();
            if (existing != null) {
                return existing;
            }
            closed = true;
            List<io.vertx.core.Future<Void>> contextClosures = builtClients.stream()
                    .map(BuiltClientResources::closeContext)
                    .toList();
            io.vertx.core.Future<Void> contexts = contextClosures.isEmpty()
                    ? io.vertx.core.Future.succeededFuture()
                    : io.vertx.core.Future.all(contextClosures).mapEmpty();
            // Release the clients and the owned runtime however the contexts close, then report the
            // contexts' result.
            io.vertx.core.Future<Void> result = contexts.<Void>transform(contextsResult -> {
                builtClients.forEach(BuiltClientResources::closeHttpClient);
                Resilience owned = ownedResilience();
                io.vertx.core.Future<Void> runtimeClosed =
                        owned == null ? io.vertx.core.Future.succeededFuture() : owned.close();
                return runtimeClosed.transform(ignored -> contextsResult.succeeded()
                        ? io.vertx.core.Future.<Void>succeededFuture()
                        : io.vertx.core.Future.<Void>failedFuture(contextsResult.cause()));
            });
            closeFuture.set(result);
            return result;
        }
    }

    private Resilience resilienceRuntime() {
        if (suppliedResilience != null) {
            return suppliedResilience;
        }
        if (ownedResilience == null) {
            synchronized (this) {
                if (ownedResilience == null) {
                    ownedResilience = Resilience.create(vertx);
                }
            }
        }
        return ownedResilience;
    }

    /**
     * Applies a configured {@code circuitBreaker} block onto the baseline breaker options. The
     * baseline is copied, so a caller-supplied options object is never mutated. When there is no
     * baseline, the block starts from the documented defaults (5 failures, 10000 ms reset) for every
     * field it omits, not from the Vert.x defaults.
     *
     * @param baseline the builder-level or interface-level options; may be {@code null}
     * @param config   the configured block
     * @return the effective options
     */
    static CircuitBreakerOptions applyCircuitBreakerConfig(
            CircuitBreakerOptions baseline, RestClientCircuitBreakerConfig config) {
        CircuitBreakerOptions options = baseline == null
                ? new CircuitBreakerOptions()
                        .setMaxFailures(DEFAULT_BREAKER_MAX_FAILURES)
                        .setResetTimeout(DEFAULT_BREAKER_RESET_TIMEOUT_MS)
                : new CircuitBreakerOptions(baseline);
        if (config.maxFailures() != null) {
            options.setMaxFailures(config.maxFailures());
        }
        if (config.timeoutMs() != null) {
            options.setTimeout(config.timeoutMs());
        }
        if (config.resetTimeoutMs() != null) {
            options.setResetTimeout(config.resetTimeoutMs());
        }
        return options;
    }

    @Nullable
    Resilience ownedResilience() {
        return suppliedResilience == null ? ownedResilience : null;
    }

    private record BuiltClientResources(RestClientResiliencePipelineFactory resilienceFactory, HttpClient httpClient) {
        io.vertx.core.Future<Void> closeContext() {
            return resilienceFactory.close();
        }

        void closeHttpClient() {
            httpClient.close();
        }
    }

    /**
     * Validates that {@code resolver} can serialize {@code param}, throwing a
     * {@link RestClientConfigurationException} if not. Shared by {@link #build(Class)}'s build-time
     * converter validation for both top-level conversion-applicable params (PATH/QUERY/HEADER/COOKIE)
     * and {@code @BeanParam} fields of the same sources — the two call sites differ only in
     * {@code kindLabel} (used in the error message to distinguish "param" from "bean-param field").
     *
     * @param resolver the effective {@link ParamConversionResolver} to probe
     * @param clientName the resolved client name, used in the error message
     * @param method the method metadata, used for the error message's method name
     * @param param the parameter (or bean field) to validate; its {@link ClientParamMeta#source()}
     *     must be one of PATH/QUERY/HEADER/COOKIE
     * @param kindLabel the label describing {@code param} in the error message ({@code "param"} or
     *     {@code "bean-param field"})
     * @throws RestClientConfigurationException if no converter can be resolved for {@code param}
     */
    private static void validateConvertible(
            ParamConversionResolver resolver,
            String clientName,
            ClientMethodMeta method,
            ClientParamMeta param,
            String kindLabel) {
        ClientParamMeta.ParamSource src = param.source();
        Class<?> rawType = param.componentType() != null ? param.componentType() : param.type();
        ConversionContext ctx = new ConversionContext(
                param.name(), ClientConversionContexts.toSource(src), rawType, rawType, null, param.annotationsLazy());
        if (!resolver.canResolve(ctx)) {
            throw new RestClientConfigurationException("REST client '" + clientName + "' method '"
                    + method.methodMetadata().name() + "': no ParamConverter registered for "
                    + src.name().toLowerCase(java.util.Locale.ROOT) + " " + kindLabel + " '"
                    + param.name() + "' of type '" + rawType.getName()
                    + "'. Register a ParamConverterBinding or ParamConverterProvider via the"
                    + " builder (paramConverterBinding/paramConverterProvider) or the"
                    + " Dagger application module.");
        }
    }

    // --- Internal helpers ---

    /**
     * Sorts interceptors in {@link dev.vertique.core.extension.OrderedExtension} order (phase, then
     * priority, then orderKey).
     *
     * @param interceptors the interceptors to sort
     * @return a new sorted list
     */
    private static List<RestClientInterceptor> sortedByPriority(List<RestClientInterceptor> interceptors) {
        return interceptors.stream()
                .sorted(dev.vertique.core.extension.OrderedExtension.comparator())
                .toList();
    }

    /**
     * Sorts context capturers in {@link dev.vertique.core.extension.OrderedExtension} order.
     *
     * @param capturers the capturers to sort
     * @return a new sorted list
     */
    private static List<RestClientContextCapturer<?>> sortedCapturers(List<RestClientContextCapturer<?>> capturers) {
        return capturers.stream()
                .sorted(dev.vertique.core.extension.OrderedExtension.comparator())
                .toList();
    }

    /**
     * One interface's claim on a resolved client name.
     *
     * @param interfaceName the claiming interface's binary name
     * @param explicit whether the name was written in {@link RestClient#name()} rather than derived
     *     from the simple class name
     */
    record NameClaim(String interfaceName, boolean explicit) {}

    /**
     * Records {@code clientInterface}'s claim on {@code clientName} and refuses a different interface
     * that resolves to the same name when either claim was not a deliberate choice.
     *
     * <p>The resolved name keys the {@code restClient.{name}.*} configuration and every per-client
     * binding built on it. A name derived from the simple class name was never chosen, so two
     * interfaces that share it — or an interface whose explicit name happens to equal another's simple
     * name — would silently share one set of overrides. Several interfaces that all write the same
     * {@link RestClient#name()} chose to share it and are accepted. Building the same interface again
     * is legal, and a build that fails after this point still holds the name.
     *
     * @param clientName the resolved client name
     * @param clientInterface the interface being built
     * @throws RestClientConfigurationException if a different interface already holds {@code clientName}
     *     and at least one of the two derived it from its simple class name
     */
    private void claimClientName(String clientName, Class<?> clientInterface) {
        if (clientNameBindings == null) {
            return;
        }
        RestClient annotation = clientInterface.getAnnotation(RestClient.class);
        NameClaim claim = new NameClaim(
                clientInterface.getName(),
                annotation != null && !annotation.name().isBlank());
        NameClaim held = clientNameBindings.putIfAbsent(clientName, claim);
        if (held != null
                && !held.interfaceName().equals(claim.interfaceName())
                && !(held.explicit() && claim.explicit())) {
            throw new RestClientConfigurationException("REST client interfaces " + held.interfaceName() + " and "
                    + claim.interfaceName() + " both resolve to the client name '" + clientName
                    + "' and at least one derives it from its simple class name, so they would share the"
                    + " 'restClient." + clientName + ".*' configuration and any per-client binding keyed on"
                    + " that name. Give each its own @RestClient(name = \"...\"), or give both the same"
                    + " explicit name if sharing is intended.");
        }
    }

    /**
     * Resolves the logical client name from the {@link RestClient#name()} annotation, falling
     * back to the interface's simple class name.
     *
     * @param clientInterface the client interface class
     * @return the resolved client name, never blank
     */
    private String resolveClientName(Class<?> clientInterface) {
        RestClient annotation = clientInterface.getAnnotation(RestClient.class);
        if (annotation != null && !annotation.name().isBlank()) {
            return annotation.name();
        }
        return clientInterface.getSimpleName();
    }

    /**
     * Resolves the base URL from the effective (possibly config-overridden) value, falling back
     * to the {@link RestClient#value()} annotation if the effective value is blank.
     *
     * @param clientInterface the client interface class
     * @param effectiveBaseUrl the current effective base URL (may be {@code null} or blank)
     * @return the resolved base URL, may be blank if neither source provides a value
     */
    private String resolveBaseUrl(Class<?> clientInterface, @Nullable String effectiveBaseUrl) {
        if (effectiveBaseUrl != null && !effectiveBaseUrl.isBlank()) {
            return effectiveBaseUrl;
        }
        RestClient annotation = clientInterface.getAnnotation(RestClient.class);
        if (annotation != null && !annotation.value().isBlank()) {
            return annotation.value();
        }
        return "";
    }

    /**
     * Resolves the effective {@link JsonProfileCodec} for this client by the frozen JSON-profile
     * precedence, highest to lowest:
     *
     * <ol>
     *   <li>an explicit {@link #jsonProfileOverride(JsonProfileCodec)} — used outright, the registry is never
     * consulted;</li>
     *   <li>the external per-client config {@code restClient.&lt;name&gt;.jsonProfile}
     *       ({@code effectiveConfig.jsonProfile()}, when non-blank);</li>
     *   <li>the builder-level {@link #jsonProfile(JsonProfileId)} (when set);</li>
     *   <li>the interface-level {@link JsonProfile} annotation (when non-blank);</li>
     *   <li>the {@code restClient.defaults.jsonProfile} boundary default
     *       ({@link #defaultsJsonProfileId}, when non-blank);</li>
     *   <li>the global {@code json.jsonProfile} default ({@link #jsonConfig}, when non-blank), or the
     *       reserved {@code vertique} floor ({@link JsonConfig#defaults()}) when neither is set.</li>
     * </ol>
     *
     * <p>Every id resolved above — {@code vertique} included — is then resolved to a profile through a
     * {@link JsonProfileRegistry}: the injected {@link #jsonProfileRegistry} when present,
     * else, for a reserved id ({@code system}, {@code vertique}, or {@code vertique-strict}), a
     * lazily-created builder-private registry seeded with no application profiles (see
     * {@link #builderPrivateRegistry()}) — so the reserved ids never require an injected registry. Any
     * other id with no injected registry (the standalone-builder case) fails fast with a
     * {@link RestClientConfigurationException}; an id no registry knows fails fast with a
     * {@link JsonProfileConfigurationException} — both at client-build time, never at first request.
     *
     * <p>Package-private so it is unit-testable in isolation.
     *
     * @param effectiveConfig the per-client external config resolved earlier in {@link #build(Class)},
     *     or {@code null} when no external config applies
     * @param clientInterface the client interface, read for the interface-level {@link JsonProfile}
     * @param clientName the resolved client name, used in error messages
     * @return the effective {@link JsonProfileCodec}; never {@code null}
     * @throws RestClientConfigurationException if a non-reserved profile is selected but no
     *     {@link JsonProfileRegistry} was seeded (standalone builder)
     * @throws dev.vertique.core.json.JsonProfileConfigurationException if the selected profile id is
     *     not registered in the resolved registry
     * @throws RestClientConfigurationException if a method-level {@link JsonProfile} is present
     */
    JsonProfileCodec resolveEffectiveProfile(
            @Nullable RestClientConfig effectiveConfig, Class<?> clientInterface, String clientName) {
        // Reject a method-level @JsonProfile before any early-return. This must run even
        // when an explicit override short-circuits resolution below, otherwise an overridden
        // client could carry a silently-ignored method-level @JsonProfile.
        validateNoMethodLevelJsonProfile(clientInterface);

        // --- Level 1: explicit override wins outright; registry is never consulted. ---
        if (this.jsonProfileOverride != null) {
            return this.jsonProfileOverride;
        }

        // --- Levels 2–6: resolve the effective profile id (first non-blank source wins; level 6
        // never returns blank — it falls to the vertique floor). ---
        JsonProfileId effectiveId = resolveEffectiveProfileId(effectiveConfig, clientInterface);

        // An injected registry resolves every id, reserved or not.
        if (this.jsonProfileRegistry != null) {
            return this.jsonProfileRegistry.profile(effectiveId);
        }

        // No injected registry: a reserved id resolves through the builder-private seeded registry
        // (built lazily, at most once per builder instance); any other id fails fast.
        DefaultJsonProfileRegistry privateRegistry = builderPrivateRegistry();
        if (privateRegistry.profileIds().contains(effectiveId)) {
            return privateRegistry.profile(effectiveId);
        }
        throw new RestClientConfigurationException(
                "REST client '" + clientName + "' selects JSON profile '" + effectiveId.value()
                        + "' but no JsonProfileRegistry is available. Build this client via the"
                        + " Dagger-provided RestClientFactory (which seeds the registry), or set an explicit"
                        + " jsonProfileOverride(...) on the builder.");
    }

    /**
     * Returns this builder's private, lazily-created {@link DefaultJsonProfileRegistry},
     * creating it on first use (at most once per builder instance).
     *
     * <p>Seeded with no application profiles ({@code Set.of()}), so it resolves exactly the reserved
     * {@code system}, {@code vertique}, and {@code vertique-strict} ids — the only ids a standalone
     * builder (no injected {@link #jsonProfileRegistry}) can ever resolve.
     *
     * @return this builder's private registry
     */
    private DefaultJsonProfileRegistry builderPrivateRegistry() {
        // Double-checked locking, as resilienceRuntime() does: build(Class) may be called from
        // several threads on one builder, and the registry must be built at most once per builder.
        DefaultJsonProfileRegistry registry = this.builderPrivateRegistry;
        if (registry == null) {
            synchronized (this) {
                registry = this.builderPrivateRegistry;
                if (registry == null) {
                    registry = new DefaultJsonProfileRegistry(Set.of());
                    this.builderPrivateRegistry = registry;
                }
            }
        }
        return registry;
    }

    /**
     * Resolves the effective {@link JsonProfileId} for this client from the first non-blank source
     * in precedence order:
     * <ol>
     *   <li>external config {@code restClient.&lt;name&gt;.jsonProfile}</li>
     *   <li>builder-level {@link #jsonProfile}</li>
     *   <li>interface-level {@link JsonProfile @JsonProfile}
     *       (see {@link #resolveInterfaceProfileId(Class)})</li>
     *   <li>{@code restClient.defaults.jsonProfile} boundary default ({@link #defaultsJsonProfileId})</li>
     *   <li>global {@code json.jsonProfile} default (this builder's {@link #jsonConfig} when set, else
     *       {@link JsonConfig#defaults()}): {@link JsonConfig#effectiveProfile()}, which is never
     *       blank and floors at the reserved {@code vertique} id.</li>
     * </ol>
     *
     * @param effectiveConfig the per-client external config, or {@code null}
     * @param clientInterface the client interface, read for the interface-level {@link JsonProfile}
     * @return the resolved profile id; never {@code null}
     */
    private JsonProfileId resolveEffectiveProfileId(
            @Nullable RestClientConfig effectiveConfig, Class<?> clientInterface) {
        // Level 2: external per-client config.
        if (effectiveConfig != null
                && effectiveConfig.jsonProfile() != null
                && !effectiveConfig.jsonProfile().isBlank()) {
            return JsonProfileId.of(effectiveConfig.jsonProfile());
        }
        // Level 3: builder-level profile.
        if (this.jsonProfile != null) {
            return this.jsonProfile;
        }
        // Level 4: interface-level @JsonProfile.
        JsonProfileId interfaceId = resolveInterfaceProfileId(clientInterface);
        if (interfaceId != null) {
            return interfaceId;
        }
        // Level 5: restClient.defaults.jsonProfile boundary default.
        if (this.defaultsJsonProfileId != null && !this.defaultsJsonProfileId.isBlank()) {
            return JsonProfileId.of(this.defaultsJsonProfileId);
        }
        // Level 6: global json.jsonProfile default, or the vertique floor when unset. Never blank.
        return this.jsonConfig != null
                ? this.jsonConfig.effectiveProfile()
                : JsonConfig.defaults().effectiveProfile();
    }

    /**
     * Resolves the interface-level profile id (Level 4) from the universal {@link JsonProfile}
     * annotation on the client interface TYPE.
     *
     * <p>{@code @JsonProfile} is the sole per-binding selection annotation for a REST client:
     * a non-blank {@link JsonProfile#value()} selects that profile; an absent or blank
     * {@code @JsonProfile} selects nothing and falls through to the next precedence level.
     *
     * @param clientInterface the client interface to read
     * @return the resolved interface-level profile id, or {@code null} when {@code @JsonProfile} is
     *     absent or blank
     */
    @Nullable
    private JsonProfileId resolveInterfaceProfileId(Class<?> clientInterface) {
        JsonProfile jsonProfileAnn = clientInterface.getAnnotation(JsonProfile.class);
        String annValue = jsonProfileAnn != null ? jsonProfileAnn.value() : null;
        if (annValue != null && !annValue.isBlank()) {
            return JsonProfileId.of(annValue);
        }
        return null;
    }

    /**
     * Rejects a method-level {@link JsonProfile} on a {@link RestClient} interface.
     *
     * <p>{@code @JsonProfile} on a rest-client interface is honored only at TYPE level — the builder
     * resolves a single {@link JsonProfileCodec} at client-build time, so a method-level annotation would
     * be a silent no-op. This guard runs unconditionally at build time (before the explicit-override
     * early-return in {@link #resolveEffectiveProfile}) so it cannot be bypassed.
     *
     * @param clientInterface the client interface to scan
     * @throws RestClientConfigurationException if any method of the interface carries a
     *     {@link JsonProfile}
     */
    private void validateNoMethodLevelJsonProfile(Class<?> clientInterface) {
        for (Method method : clientInterface.getMethods()) {
            if (method.isAnnotationPresent(JsonProfile.class)) {
                throw new RestClientConfigurationException("REST client interface '" + clientInterface.getName()
                        + "' declares @JsonProfile on method '" + method.getName()
                        + "'. @JsonProfile is honored only at the TYPE level on a @RestClient interface"
                        + " — move it to the interface declaration.");
            }
        }
    }

    /**
     * Creates a fresh governed client using the effective {@link WebClientOptions} and
     * {@link PoolOptions}. If no options were provided, defaults are used; the options always reach
     * the governed builder so that redirects are followed as Vert.x's default does.
     *
     * @param effectiveWebClientOptions the effective WebClient options to apply; {@code null} for defaults
     * @param effectivePoolOptions the pool options to apply; {@code null} for defaults
     * @return a new governed client
     */
    private HttpClient buildHttpClient(
            @Nullable WebClientOptions effectiveWebClientOptions, @Nullable PoolOptions effectivePoolOptions) {
        HttpClientBuilder governed = transportFactory.create(vertx);
        governed.webClientOptions(
                effectiveWebClientOptions != null ? effectiveWebClientOptions : new WebClientOptions());
        if (effectivePoolOptions != null) {
            governed.poolOptions(effectivePoolOptions);
        }
        governed.readTimeout(0, TimeUnit.MILLISECONDS).maxResponseBytes(0).maxRequestBytes(0);
        return governed.build();
    }

    /**
     * Merges the per-client {@code webClient} config bag onto the base {@link WebClientOptions} and
     * reconstructs the options.
     *
     * <p>The bag is already normalized to Vert.x's native field names at the module boundary (see
     * {@link RestClientConfig#normalizeWebClientKeys(JsonObject)}) — the 7 framework duration keys
     * (e.g. {@code connectTimeoutMs}, {@code keepAliveTimeoutSeconds}) have been translated to their
     * Vert.x option names — so this method merges the bag directly without further renaming.
     * Non-duration fields ({@code ssl}, {@code verifyHost}, {@code keepAlive}, …) pass through.
     *
     * @param base   the base options; {@code null} is treated as a fresh default instance
     * @param config the normalized {@code webClient} config bag (Vert.x-native field names)
     * @return new {@link WebClientOptions} with the config merged on top of base
     */
    private static WebClientOptions applyWebClientConfig(@Nullable WebClientOptions base, JsonObject config) {
        JsonObject baseJson = base != null ? base.toJson() : new JsonObject();
        baseJson.mergeIn(config);
        return new WebClientOptions(baseJson);
    }
}
