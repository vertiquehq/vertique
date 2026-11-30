// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import dagger.BindsOptionalOf;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.IntoSet;
import dagger.multibindings.Multibinds;
import dev.vertique.core.lifecycle.ComposeValidator;
import dev.vertique.mcp.interceptor.McpRequestInterceptor;
import dev.vertique.mcp.interceptor.McpToolInterceptor;
import dev.vertique.mcp.lifecycle.McpRequestCompletedListener;
import dev.vertique.mcp.lifecycle.McpRequestLifecycleObserver;
import dev.vertique.mcp.tool.McpExceptionMapper;
import dev.vertique.mcp.tool.McpExceptionMapperCustomizer;
import dev.vertique.mcp.tool.McpToolInvoker;
import dev.vertique.ratelimit.RateLimiters;
import dev.vertique.rest.core.config.HttpConfig;
import dev.vertique.rest.core.router.RouterCustomizer;
import dev.vertique.rest.core.router.RouterMount;
import dev.vertique.rest.core.security.RouteAuthHandler;
import dev.vertique.rest.security.IdentityResolutionMiddleware;
import dev.vertique.rest.security.RequestOriginCapturer;
import dev.vertique.security.authz.ActionRegistry;
import dev.vertique.security.authz.Authorizer;
import jakarta.inject.Singleton;
import jakarta.validation.Validator;
import java.util.Optional;
import java.util.Set;

/** Dagger composition module for the optional MCP HTTP server. */
@Module
public abstract class McpServerModule {
    private McpServerModule() {}

    /** Declares the zero-or-more neutral lifecycle-observer extension set. */
    @Multibinds
    abstract Set<McpRequestLifecycleObserver> lifecycleObservers();

    /** Declares the zero-or-more post-transport completion-listener extension set. */
    @Multibinds
    abstract Set<McpRequestCompletedListener> completedListeners();

    /**
     * Declares the zero-or-more ordered, rejective pre-dispatch request-interceptor extension set.
     * {@link McpRequestDispatcher} sorts and validates the contributed set once at
     * construction, so a graph with no contributions resolves an empty ordered chain.
     */
    @Multibinds
    abstract Set<McpRequestInterceptor> requestInterceptors();

    /**
     * Declares the zero-or-more ordered, rejective post-validation tool-interceptor extension set.
     * {@link McpRequestDispatcher} sorts and validates the contributed set once at
     * construction, so a graph with no contributions resolves an empty ordered chain.
     */
    @Multibinds
    abstract Set<McpToolInterceptor> toolInterceptors();

    /**
     * Declares the zero-or-more generated tool invoker extension point. {@code vertique-codegen-mcp}
     * contributes into this set; a graph with no generated tools resolves an empty set, so {@link
     * #toolRegistry} still builds (an empty registry) without a generated module present.
     */
    @Multibinds
    abstract Set<McpToolInvoker> toolInvokers();

    /**
     * Declares the zero-or-more ordered tool-failure translation extension set. {@link #exceptionMapper} applies the
     * contributed set once at startup, so a graph with no contributions resolves a mapper that translates nothing.
     */
    @Multibinds
    abstract Set<McpExceptionMapperCustomizer> mcpExceptionMapperCustomizers();

    /**
     * Declares the optional application-bound {@link Validator}: when present, generated tool
     * invokers route tool-input Bean Validation through it; when absent, they fall back to {@code
     * vertique-mcp-core}'s zero-config {@code McpBeanValidation} default.
     */
    @BindsOptionalOf
    abstract Validator validator();

    /** Declares the optional rate-limit runtime required only by configured MCP admission policies. */
    @BindsOptionalOf
    abstract RateLimiters rateLimiters();

    /**
     * Declares {@link ActionRegistry} as an optional binding, so mount validation can check that the
     * action a typed access policy requires is registered without requiring {@code
     * SecurityAuthzModule}. Another module may declare the same optional binding; Dagger merges the
     * declarations.
     */
    @BindsOptionalOf
    abstract ActionRegistry actionRegistry();

    /**
     * Builds the one immutable, global-name-ordered tool registry {@link McpRequestDispatcher}'s {@code
     * tools/list} listing scans.
     */
    @Provides
    @Singleton
    static McpToolRegistry toolRegistry(Set<McpToolInvoker> toolInvokers) {
        return McpToolRegistry.build(toolInvokers);
    }

    /**
     * Assembles the tool-failure mapper once at startup, applying every contributed customizer in {@link
     * dev.vertique.core.extension.OrderedExtension#comparator()} order; a customizer that throws fails startup.
     */
    @Provides
    @Singleton
    static McpExceptionMapper exceptionMapper(Set<McpExceptionMapperCustomizer> customizers) {
        return McpFailureHandling.assemble(customizers);
    }

    /** Builds the immutable MCP tool-admission plan during component composition. */
    @Provides
    @Singleton
    static McpToolAdmission mcpToolAdmission(
            McpServerConfig config, McpToolRegistry registry, Optional<RateLimiters> rateLimiters) {
        return McpToolAdmission.create(config, registry, rateLimiters);
    }

    /** Contributes profile validation to the mandatory compose-validation phase. */
    @Provides
    @Singleton
    @IntoSet
    static ComposeValidator jsonProfileDefaultValidator(McpJsonProfileDefaultValidator validator) {
        return validator;
    }

    /**
     * Contributes the mandatory input-processing binding guard to the compose-validation phase.
     * Merely constructing {@link McpInputProcessingCompositionValidator}
     * requires a direct {@link dev.vertique.sanitization.processing.InputObjectProcessor} binding, so a
     * composition that omits one fails Dagger compilation before any route mounts — regardless of
     * how many tools are registered.
     */
    @Provides
    @Singleton
    @IntoSet
    static ComposeValidator inputProcessingCompositionValidator(McpInputProcessingCompositionValidator validator) {
        return validator;
    }

    /**
     * Constructs the bounded configuration validator used before every MCP mount. The optional {@link
     * ActionRegistry} lets it reject a typed action tool whose action is not registered.
     */
    @Provides
    @Singleton
    static McpServerConfigValidator configValidator(Optional<ActionRegistry> actionRegistry) {
        return new McpServerConfigValidator(actionRegistry);
    }

    /**
     * Contributes the validated MCP mount to the application's plain Vert.x router.
     *
     * <p>{@code authorizer} threads the optional core {@link Authorizer} into mount validation so a
     * registry publishing an {@code @RequiresAction} tool with no engine installed is rejected here,
     * before any route mounts — resolved the same way {@code SecurityPolicyEnforcer}
     * already resolves it, via the {@code AuthModule}-declared optional binding.
     */
    @Provides
    @Singleton
    @IntoSet
    static RouterMount routerMount(
            McpServerConfig config,
            McpServerConfigValidator configValidator,
            McpRequestDispatcher dispatcher,
            Set<RouteAuthHandler> routeAuthHandlers,
            IdentityResolutionMiddleware identityResolutionMiddleware,
            HttpConfig httpConfig,
            McpToolRegistry toolRegistry,
            RequestOriginCapturer originCapturer,
            Optional<Authorizer> authorizer) {
        return new McpRouterMount(
                config,
                configValidator,
                dispatcher,
                routeAuthHandlers,
                identityResolutionMiddleware,
                httpConfig,
                toolRegistry,
                originCapturer,
                authorizer);
    }

    /**
     * Contributes the main-router customization that makes MCP answer every failure of a request it
     * admitted, ahead of any earlier mount's or application's failure handler.
     */
    @Provides
    @Singleton
    @IntoSet
    static RouterCustomizer failureOwnership(McpServerConfig config, McpRequestDispatcher dispatcher) {
        return new McpFailureOwnership(config, dispatcher);
    }
}
