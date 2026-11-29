// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.rest.jaxrs;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.vertique.core.input.InputFieldNameResolver;
import dev.vertique.core.json.JsonProfileCodec;
import dev.vertique.core.json.VertiqueJson;
import dev.vertique.core.validation.BeanValidator;
import dev.vertique.core.validation.ParameterViolation;
import dev.vertique.json.Jackson2JsonProfileCodec;
import dev.vertique.json.JacksonFieldNameResolver;
import dev.vertique.rest.core.RestValidationException;
import dev.vertique.rest.core.context.RestContextResolution;
import dev.vertique.rest.core.convert.ParamConversionResolver;
import dev.vertique.rest.core.interceptor.OperationContext;
import dev.vertique.rest.core.interceptor.OperationInterceptor;
import dev.vertique.rest.core.request.RequestBodyDecoder;
import dev.vertique.rest.jaxrs.request.BoundRequest;
import dev.vertique.rest.jaxrs.request.DefaultBoundRequest;
import dev.vertique.rest.jaxrs.routing.JaxRsOperationDescriptor;
import dev.vertique.rest.jaxrs.runtime.GeneratedJaxRsSupport;
import dev.vertique.rest.jaxrs.runtime.ResourceExecutionPlan;
import dev.vertique.sanitization.processing.InputObjectProcessor;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Nullable;
import java.lang.reflect.InvocationTargetException;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Vert.x Handler that bridges a RoutingContext to a JAX-RS resource method invocation.
 * Handles parameter extraction, method invocation, Future resolution, and response dispatch.
 *
 * <p>Integrates operation interceptors, failure mapping, and type-based response handling:
 * <ol>
 *   <li>{@link OperationInterceptor#beforeOperation} chain (with {@link OperationContext})</li>
 *   <li>Sync {@link OperationInterceptor#onOperation} observers</li>
 *   <li>Method invocation + parameter extraction</li>
 *   <li>On success: {@link OperationInterceptor#afterOperation} chain, then sync
 *       {@link OperationInterceptor#onSuccess} observers, then {@link ResponsePipeline#produce}</li>
 *   <li>On failure: sync {@link OperationInterceptor#onError} observers, then
 *       {@link OperationInterceptor#recoverOperation} chain (recovery attempt),
 *       then {@link ErrorPipeline#mapToResponse}</li>
 *   <li>All paths converge at {@link ResponsePipeline#sendResponse} so that
 *       {@link dev.vertique.rest.core.interceptor.RequestInterceptor#transformResponse} and
 *       {@link dev.vertique.rest.core.interceptor.RequestInterceptor#afterResponse} fire for every response</li>
 * </ol>
 */
public class ResourceMethodInvoker implements Handler<RoutingContext> {

    /** Context data key for the {@code @Produces} media type list set by the invoker. */
    static final String CTX_KEY_PRODUCES = "dev.vertique.produces";

    private final ResourceMethodMeta meta;
    private final ErrorPipeline errorPipeline;
    private final ResponsePipeline responsePipeline;
    private final @Nullable BeanValidator beanValidator;
    private final OperationInterceptorChain interceptorChain;
    private final ParameterExtractor parameterExtractor;
    private final @Nullable GeneratedJaxRsSupport generatedSupport;

    /**
     * The framework conversion resolver threaded into the {@link ParameterExtractor} and into every
     * {@link DefaultBoundRequest} this invoker constructs, so application converter bindings and JAX-RS
     * providers participate in inbound binding (the 3-site propagation contract).
     */
    private final ParamConversionResolver paramConversionResolver;

    /**
     * Effective request-body {@link JsonProfileCodec} resolved once at router-build time for this method
     * or {@code null} when the effective JSON profile is {@code vertx} (the default).
     * When non-null it is stashed on the {@link RoutingContext} under
     * {@link BoundRequest#KEY_RESOLVED_BODY_PROFILE} so the binding/materialization layers can use the
     * selected profile; when {@code null} the existing default body path runs unchanged.
     */
    private final @Nullable JsonProfileCodec resolvedBodyProfile;

    /**
     * The route's wire &rarr; Java property-name projection for its bodies, handed to
     * {@link ConstraintViolationMapper} to report a body violation under the wire names.
     */
    private final InputFieldNameResolver bodyNameResolver;

    /**
     * The mapper {@link #bodyNameResolver} was built from, captured when the route was registered:
     * the resolved profile mapper, or the process codec's own mapper at that time when the route
     * resolved to it. A body violation is reported as a pointer only when the mapper that bound the
     * body is this one.
     */
    private final ObjectMapper projectionMapper;

    /**
     * Operation descriptor derived once from {@link #meta} via
     * {@link ResourceMethodMetaToDescriptorAdapter}. Drives the {@link DefaultBoundRequest} binding
     * model on the reflective dispatch path so multiplicity and scalar coercion follow the
     * route's declared parameters.
     */
    private final JaxRsOperationDescriptor descriptor;

    /**
     * Creates a new invoker for the given resource method.
     *
     * @param meta                  metadata describing the JAX-RS resource method
     * @param interceptors          sorted list of operation interceptors
     * @param errorPipeline         shared error mapping pipeline
     * @param responsePipeline      unified response pipeline for producing and sending responses
     * @param restContextResolution coordinator for the {@link RestContextResolution} resolver chain
     * @param decoders              priority-sorted list of request body decoders
     * @param beanValidator         optional Bean Validation implementation; {@code null} when
     *                              {@code ValidationModule} is not included — validation is skipped
     * @param objectProcessor       optional input object processor for canonicalization and sanitization;
     *                              {@code null} when {@code SanitizationModule} is not included —
     *                              input processing is skipped
     * @param resolvedBodyProfile   effective request-body {@link JsonProfileCodec} resolved once at
     *                              router-build time for this method; {@code null} when
     *                              the effective JSON profile is {@code vertx} (the default), in which
     *                              case the existing default body path runs unchanged
     * @param paramConversionResolver the framework parameter-conversion resolver threaded into the
     *                              {@link ParameterExtractor} and the per-request
     *                              {@link DefaultBoundRequest}; must not be {@code null}
     */
    public ResourceMethodInvoker(
            ResourceMethodMeta meta,
            List<OperationInterceptor> interceptors,
            ErrorPipeline errorPipeline,
            ResponsePipeline responsePipeline,
            RestContextResolution restContextResolution,
            List<RequestBodyDecoder> decoders,
            @Nullable BeanValidator beanValidator,
            @Nullable InputObjectProcessor objectProcessor,
            @Nullable JsonProfileCodec resolvedBodyProfile,
            ParamConversionResolver paramConversionResolver) {
        this(
                meta,
                interceptors,
                errorPipeline,
                responsePipeline,
                restContextResolution,
                decoders,
                beanValidator,
                objectProcessor,
                resolvedBodyProfile,
                paramConversionResolver,
                JacksonFieldNameResolver.forRoute(bodyMapper(resolvedBodyProfile)));
    }

    /**
     * Creates a new invoker with an explicit body-name projection, so a router build can share one
     * projection cache across every route that materializes its body with the same
     * {@link ObjectMapper} instead of introspecting each body type once per route.
     *
     * @param meta                  metadata describing the JAX-RS resource method
     * @param interceptors          sorted list of operation interceptors
     * @param errorPipeline         shared error mapping pipeline
     * @param responsePipeline      unified response pipeline for producing and sending responses
     * @param restContextResolution coordinator for the {@link RestContextResolution} resolver chain
     * @param decoders              priority-sorted list of request body decoders
     * @param beanValidator         optional Bean Validation implementation; {@code null} skips validation
     * @param objectProcessor       optional input object processor; {@code null} skips input processing
     * @param resolvedBodyProfile   effective request-body profile, or {@code null} when the
     *                              route's profile resolved to the process codec's own profile
     * @param paramConversionResolver the framework parameter-conversion resolver; must not be {@code null}
     * @param bodyNameResolver      the wire &rarr; Java property-name projection for this route's OBJECT
     *                              bodies; must be built from {@code resolvedBodyProfile} (or
     *                              the process profile when it is {@code null}), because that
     *                              is the mapper whose naming decides which declared policies apply
     */
    public ResourceMethodInvoker(
            ResourceMethodMeta meta,
            List<OperationInterceptor> interceptors,
            ErrorPipeline errorPipeline,
            ResponsePipeline responsePipeline,
            RestContextResolution restContextResolution,
            List<RequestBodyDecoder> decoders,
            @Nullable BeanValidator beanValidator,
            @Nullable InputObjectProcessor objectProcessor,
            @Nullable JsonProfileCodec resolvedBodyProfile,
            ParamConversionResolver paramConversionResolver,
            InputFieldNameResolver bodyNameResolver) {
        this(
                meta,
                interceptors,
                errorPipeline,
                responsePipeline,
                restContextResolution,
                decoders,
                beanValidator,
                objectProcessor,
                resolvedBodyProfile,
                paramConversionResolver,
                bodyNameResolver,
                ResourceMethodMetaToDescriptorAdapter.adapt(meta, null));
    }

    /**
     * Creates a new invoker that uses the operation descriptor the router build already produced, so
     * the descriptor the route was validated with, the operation the request's completion event
     * carries, and the {@link OperationContext#operation()} every interceptor receives are one
     * instance.
     *
     * <p><strong>The body-name resolver must have been built from the mapper this constructor uses for
     * the projection</strong>: the mapper of {@code resolvedBodyProfile}, or of the process profile when that is
     * {@code null}. A resolver built from another mapper cannot be detected here. The projection only decides
     * whether a segment can be confirmed against the document, so a resolver that does not match the
     * mapper makes pointers shorter than the violated location, up to {@code ""}; it never rewrites a
     * segment into a different name.
     *
     * @param meta                  metadata describing the JAX-RS resource method
     * @param interceptors          sorted list of operation interceptors
     * @param errorPipeline         shared error mapping pipeline
     * @param responsePipeline      unified response pipeline for producing and sending responses
     * @param restContextResolution coordinator for the {@link RestContextResolution} resolver chain
     * @param decoders              priority-sorted list of request body decoders
     * @param beanValidator         optional Bean Validation implementation; {@code null} skips validation
     * @param objectProcessor       optional input object processor; {@code null} skips input processing
     * @param resolvedBodyProfile   effective request-body profile, or {@code null} when the route's
     *                              profile resolved to the process codec's own profile
     * @param paramConversionResolver the framework parameter-conversion resolver; must not be {@code null}
     * @param bodyNameResolver      the wire &rarr; Java property-name projection for this route's OBJECT
     *                              bodies
     * @param descriptor            the route's operation descriptor, adapted from {@code meta}; must not
     *                              be {@code null}
     * @throws NullPointerException if {@code descriptor} is {@code null}
     */
    ResourceMethodInvoker(
            ResourceMethodMeta meta,
            List<OperationInterceptor> interceptors,
            ErrorPipeline errorPipeline,
            ResponsePipeline responsePipeline,
            RestContextResolution restContextResolution,
            List<RequestBodyDecoder> decoders,
            @Nullable BeanValidator beanValidator,
            @Nullable InputObjectProcessor objectProcessor,
            @Nullable JsonProfileCodec resolvedBodyProfile,
            ParamConversionResolver paramConversionResolver,
            InputFieldNameResolver bodyNameResolver,
            JaxRsOperationDescriptor descriptor) {
        this(
                meta,
                interceptors,
                errorPipeline,
                responsePipeline,
                restContextResolution,
                decoders,
                beanValidator,
                objectProcessor,
                resolvedBodyProfile,
                paramConversionResolver,
                bodyNameResolver,
                descriptor,
                bodyMapper(resolvedBodyProfile));
    }

    /**
     * Creates a new invoker that also names the mapper the body-name projection was built from.
     *
     * @param meta                  metadata describing the JAX-RS resource method
     * @param interceptors          sorted list of operation interceptors
     * @param errorPipeline         shared error mapping pipeline
     * @param responsePipeline      unified response pipeline for producing and sending responses
     * @param restContextResolution coordinator for the {@link RestContextResolution} resolver chain
     * @param decoders              priority-sorted list of request body decoders
     * @param beanValidator         optional Bean Validation implementation; {@code null} skips validation
     * @param objectProcessor       optional input object processor; {@code null} skips input processing
     * @param resolvedBodyProfile   effective request-body profile, or {@code null} when the route's
     *                              profile resolved to the process codec's own profile
     * @param paramConversionResolver the framework parameter-conversion resolver; must not be {@code null}
     * @param bodyNameResolver      the wire &rarr; Java property-name projection for this route's OBJECT
     *                              bodies
     * @param descriptor            the route's operation descriptor, adapted from {@code meta}; must not
     *                              be {@code null}
     * @param projectionMapper      the mapper {@code bodyNameResolver} was built from, captured at
     *                              registration
     * @throws NullPointerException if {@code descriptor} is {@code null}
     */
    ResourceMethodInvoker(
            ResourceMethodMeta meta,
            List<OperationInterceptor> interceptors,
            ErrorPipeline errorPipeline,
            ResponsePipeline responsePipeline,
            RestContextResolution restContextResolution,
            List<RequestBodyDecoder> decoders,
            @Nullable BeanValidator beanValidator,
            @Nullable InputObjectProcessor objectProcessor,
            @Nullable JsonProfileCodec resolvedBodyProfile,
            ParamConversionResolver paramConversionResolver,
            InputFieldNameResolver bodyNameResolver,
            JaxRsOperationDescriptor descriptor,
            ObjectMapper projectionMapper) {
        this.meta = meta;
        this.errorPipeline = errorPipeline;
        this.responsePipeline = responsePipeline;
        this.beanValidator = beanValidator;
        this.resolvedBodyProfile = resolvedBodyProfile;
        this.bodyNameResolver = bodyNameResolver;
        this.projectionMapper = projectionMapper;
        this.paramConversionResolver = paramConversionResolver;
        this.interceptorChain = new OperationInterceptorChain(interceptors != null ? interceptors : List.of());
        // The body-name projection comes from the mapper that actually materializes this route's body —
        // the resolved profile mapper, or the process codec's own mapper when the route resolved to it.
        // Without it the engine would look up a renamed field's metadata by its wire key and silently
        // skip its declared @Canonicalize/@Sanitize.
        this.parameterExtractor = new ParameterExtractor(
                meta,
                decoders != null ? decoders : List.of(),
                restContextResolution,
                objectProcessor,
                paramConversionResolver,
                bodyNameResolver);
        // Adapter: wraps the per-route ParameterExtractor and exposes its policy-accepting
        // helpers to any generated ResourceExecutionPlan. Always wired; whether it actually runs
        // depends on whether meta.executionPlan() is non-null (which only happens when the
        // ExecutionPlanEmitter has produced a plan for this method).
        this.generatedSupport = new ParameterExtractorBackedSupport(this.parameterExtractor);
        // The descriptor is built once, so the reflective path can construct a DefaultBoundRequest per
        // request without re-deriving the parameter model, and the same instance is the operation
        // every interceptor sees on its OperationContext.
        this.descriptor = Objects.requireNonNull(descriptor, "descriptor");
    }

    /**
     * Backward-compatible constructor that omits the resolved request-body profile (defaults to
     * {@code null}, i.e. the {@code vertx} default body path). Existing call sites that have not yet
     * been migrated to pass it continue to compile.
     *
     * @param meta                  metadata describing the JAX-RS resource method
     * @param interceptors          sorted list of operation interceptors
     * @param errorPipeline         shared error mapping pipeline
     * @param responsePipeline      unified response pipeline for producing and sending responses
     * @param restContextResolution coordinator for the {@link RestContextResolution} resolver chain
     * @param decoders              priority-sorted list of request body decoders
     * @param beanValidator         optional Bean Validation implementation; {@code null} when
     *                              {@code ValidationModule} is not included — validation is skipped
     * @param objectProcessor       optional input object processor for canonicalization and sanitization;
     *                              {@code null} when {@code SanitizationModule} is not included —
     *                              input processing is skipped
     */
    public ResourceMethodInvoker(
            ResourceMethodMeta meta,
            List<OperationInterceptor> interceptors,
            ErrorPipeline errorPipeline,
            ResponsePipeline responsePipeline,
            RestContextResolution restContextResolution,
            List<RequestBodyDecoder> decoders,
            @Nullable BeanValidator beanValidator,
            @Nullable InputObjectProcessor objectProcessor) {
        this(
                meta,
                interceptors,
                errorPipeline,
                responsePipeline,
                restContextResolution,
                decoders,
                beanValidator,
                objectProcessor,
                null,
                dev.vertique.rest.jaxrs.convert.ConversionContexts.defaultResolver());
    }

    /**
     * Backward-compatible constructor that omits the parameter-conversion resolver (defaults to the
     * framework built-ins-only resolver). Existing call sites that pass a resolved body mapper but
     * predate the conversion-resolver wiring continue to compile.
     *
     * @param meta                  metadata describing the JAX-RS resource method
     * @param interceptors          sorted list of operation interceptors
     * @param errorPipeline         shared error mapping pipeline
     * @param responsePipeline      unified response pipeline for producing and sending responses
     * @param restContextResolution coordinator for the {@link RestContextResolution} resolver chain
     * @param decoders              priority-sorted list of request body decoders
     * @param beanValidator         optional Bean Validation implementation; {@code null} skips validation
     * @param objectProcessor       optional input object processor; {@code null} skips input processing
     * @param resolvedBodyProfile   effective request-body profile, or {@code null} for the
     *                              {@code vertx} default
     */
    public ResourceMethodInvoker(
            ResourceMethodMeta meta,
            List<OperationInterceptor> interceptors,
            ErrorPipeline errorPipeline,
            ResponsePipeline responsePipeline,
            RestContextResolution restContextResolution,
            List<RequestBodyDecoder> decoders,
            @Nullable BeanValidator beanValidator,
            @Nullable InputObjectProcessor objectProcessor,
            @Nullable JsonProfileCodec resolvedBodyProfile) {
        this(
                meta,
                interceptors,
                errorPipeline,
                responsePipeline,
                restContextResolution,
                decoders,
                beanValidator,
                objectProcessor,
                resolvedBodyProfile,
                dev.vertique.rest.jaxrs.convert.ConversionContexts.defaultResolver());
    }

    /**
     * The mapper the route's bodies are introspected through: the resolved profile's, or the process
     * profile's when the route resolved to it.
     */
    private static ObjectMapper bodyMapper(@Nullable JsonProfileCodec profile) {
        return Jackson2JsonProfileCodec.objectMapper(profile != null ? profile : VertiqueJson.codec());
    }

    /**
     * Handles the routing context by running the full request lifecycle pipeline.
     *
     * @param ctx the current routing context
     */
    @Override
    public void handle(RoutingContext ctx) {
        OperationContext opCtx = new OperationContext(
                meta.operationId(), ctx, meta.methodAnnotations(), meta.classAnnotations(), Map.of(), descriptor);
        interceptorChain
                .chainBeforeOperationInterceptors(opCtx, 0)
                .compose(finalOpCtx -> {
                    interceptorChain.fireOnOperation(finalOpCtx);
                    return invokeMethod(ctx)
                            .compose(result -> interceptorChain.chainAfterOperationInterceptors(finalOpCtx, result, 0))
                            .map(result -> {
                                interceptorChain.fireOnSuccess(finalOpCtx, result);
                                return responsePipeline.produce(ctx, meta.returnsVoid() ? null : result);
                            })
                            .recover(cause -> {
                                interceptorChain.fireOnError(finalOpCtx, cause);
                                return interceptorChain
                                        .chainRecoverOperationInterceptors(finalOpCtx, cause, 0)
                                        .map(recovered ->
                                                responsePipeline.produce(ctx, meta.returnsVoid() ? null : recovered))
                                        .recover(finalCause -> errorPipeline.mapToResponse(ctx, finalCause));
                            });
                })
                .recover(cause -> errorPipeline.mapToResponse(ctx, cause))
                .onSuccess(response -> responsePipeline.sendResponse(ctx, response))
                .onFailure(cause -> responsePipeline.sendFallback500(ctx, cause));
    }

    /**
     * Invokes the JAX-RS resource method and returns the result as a Future.
     * Unwraps {@code Future<T>} return values automatically.
     *
     * @param ctx the current routing context
     * @return a Future that completes with the method return value
     */
    private Future<Object> invokeMethod(RoutingContext ctx) {
        try {
            if (!meta.mediaTypes().produces().isEmpty()) {
                ctx.data().put(CTX_KEY_PRODUCES, meta.mediaTypes().produces());
            }

            // Plan-or-reflective dispatch. When meta carries a generated execution
            // plan AND a runtime support adapter is wired, the plan owns argument extraction and
            // direct invocation. Otherwise the reflective path runs (ParameterExtractor +
            // Method.invoke), unchanged. Bean Validation, interceptors, and the response/error
            // pipeline run around both paths identically.
            final ResourceExecutionPlan plan = meta.executionPlan();
            final GeneratedJaxRsSupport support = generatedSupport;

            // The resolved request-body profile (when a profile other than the process codec's
            // applies
            // to this method) is stashed on the RoutingContext by a per-route handler installed AHEAD of
            // the validation gate in JaxRsRouteRegistrar — not here — so the gate's own body bind (which
            // runs before this invoker under the default web-validation strategy) reads it too and the
            // profile owns the FIRST PARSE on every body path. As a defensive backstop for any
            // dispatch path that reaches the invoker without that pre-gate handler having run, ensure the
            // profile is present before the bound request is built or read below. Absent key == vertx
            // default.
            if (resolvedBodyProfile != null && ctx.get(BoundRequest.KEY_RESOLVED_BODY_PROFILE) == null) {
                ctx.put(BoundRequest.KEY_RESOLVED_BODY_PROFILE, resolvedBodyProfile);
            }

            // Bind the request once and stash it so the generated path's deserializeBody can
            // reuse the same bound body the reflective path reads — both paths run on BoundRequest.
            // Read-if-present: a pre-dispatch validation gate may have already built and stashed the
            // bound request, in which case the gate and the invoker must share that one instance (one
            // bind, one body read). Only build a fresh one when none was stashed.
            BoundRequest boundRequest = ctx.get(BoundRequest.KEY_META_DATA_BOUND_REQUEST);
            if (boundRequest == null) {
                boundRequest = new DefaultBoundRequest(ctx, descriptor, paramConversionResolver);
                ctx.put(BoundRequest.KEY_META_DATA_BOUND_REQUEST, boundRequest);
            }

            Object[] args;
            Object result;
            if (plan != null && support != null) {
                args = plan.extractArguments(ctx, boundRequest, support);
                if (beanValidator != null) {
                    validateArguments(ctx, args);
                }
                result = plan.invoke(meta.resourceInstance(), args);
            } else {
                args = parameterExtractor.extractArguments(ctx, boundRequest);
                if (beanValidator != null) {
                    validateArguments(ctx, args);
                }
                result = meta.method().invoke(meta.resourceInstance(), args);
            }

            if (meta.returnsFuture()) {
                @SuppressWarnings("unchecked")
                Future<Object> future = (Future<Object>) result;
                return future;
            } else {
                return Future.succeededFuture(result);
            }
        } catch (InvocationTargetException e) {
            return Future.failedFuture(e.getCause());
        } catch (Throwable t) {
            return Future.failedFuture(t);
        }
    }

    /**
     * Validates method arguments using Bean Validation when a validator is available.
     * Uses {@link ConstraintViolationMapper} to map violations to REST-specific error details.
     *
     * @param ctx  the current routing context, which carries how the body was bound
     * @param args the extracted method arguments
     * @throws RestValidationException if any constraints are violated
     */
    private void validateArguments(RoutingContext ctx, Object[] args) {
        List<ParameterViolation> violations = (meta.validationGroups() != null)
                ? beanValidator.checkParameters(meta.resourceInstance(), meta.method(), args, meta.validationGroups())
                : beanValidator.checkParameters(meta.resourceInstance(), meta.method(), args);
        if (!violations.isEmpty()) {
            throw ConstraintViolationMapper.toRestValidationException(
                    meta, violations, ctx, bodyNameResolver, projectionMapper);
        }
    }
}
