// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.server;

import dev.vertique.core.exception.TooManyRequestsException;
import dev.vertique.core.extension.OrderedExtension;
import dev.vertique.mcp.tool.McpExceptionMapper;
import dev.vertique.mcp.tool.McpExceptionMapperCustomizer;
import dev.vertique.mcp.tool.McpToolErrorException;
import dev.vertique.mcp.tool.McpToolResult;
import dev.vertique.ratelimit.exception.RateLimitUnavailableException;
import dev.vertique.resilience.exception.ResilienceTimeoutException;
import dev.vertique.resilience.exception.ResilienceUnavailableException;
import jakarta.annotation.Nullable;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;

/**
 * Translates a failed tool invocation through the application's {@link McpExceptionMapper} and finds the exception
 * that decides how the failure is answered.
 *
 * <p>{@link McpToolsCallHandler} hands it a failure from exactly two sites: the generated invocation throwing, or
 * its future failing. A {@link VirtualMachineError} is neither translated nor recognized as a tool error. Any other
 * failure is translated once, with the tool name as context; a translator that throws or returns {@code null}
 * leaves the failure as it was and only the translator's class name is logged. The result is then searched by the
 * bounded cause walk for the nearest recognized exception, with {@link McpToolErrorException} recognized beside the
 * rate-limit and resilience exceptions.
 *
 * <p>Every other failure site of a call (preparation, a {@code null} result, normalization, output validation and
 * whatever happens after normalization) classifies through {@link #nearestRecognized(Throwable, boolean)} without
 * the tool error, and never translates.
 */
@Slf4j
final class McpFailureHandling {

    /** The most causes the classification walk follows past the failure itself. */
    private static final int MAX_CAUSE_HOPS = 8;

    private final McpExceptionMapper mapper;

    /**
     * Creates the failure handling over an assembled mapper.
     *
     * @param mapper the mapper assembled once at startup
     */
    McpFailureHandling(McpExceptionMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * Assembles the mapper once at startup, applying {@code customizers} in {@link OrderedExtension#comparator()}
     * order so the customizer that sorts later wins for the same class. A customizer that throws fails startup.
     *
     * @param customizers every contributed customizer
     * @return the assembled mapper
     */
    static McpExceptionMapper assemble(Set<McpExceptionMapperCustomizer> customizers) {
        McpExceptionMapper mapper = new McpExceptionMapper();
        customizers.stream().sorted(OrderedExtension.comparator()).forEach(c -> c.customize(mapper));
        return mapper;
    }

    /**
     * Resolves a failed invocation: either the error result to answer on the handler-result path, or the failure
     * the internal fallback classifies.
     *
     * @param failure what the invocation threw, or the cause its future failed with
     * @param toolName the resolved tool's name, the translation context
     * @return the resolution
     */
    Resolution resolve(Throwable failure, String toolName) {
        if (failure instanceof VirtualMachineError) {
            return new Resolution(null, failure);
        }
        Throwable translated = translate(failure, toolName);
        if (nearestRecognized(translated, true) instanceof McpToolErrorException toolError) {
            return new Resolution(toolError.errorResult(), translated);
        }
        return new Resolution(null, translated);
    }

    private Throwable translate(Throwable failure, String toolName) {
        Throwable translated;
        try {
            translated = mapper.translate(failure, toolName);
        } catch (Exception | LinkageError | AssertionError | StackOverflowError translatorFailure) {
            logUntranslated(failure);
            return failure;
        }
        if (translated == null) {
            logUntranslated(failure);
            return failure;
        }
        return translated;
    }

    /** Logs the translator's class name only, never the failure's or the translator failure's text. */
    private void logUntranslated(Throwable failure) {
        log.warn(
                "MCP exception translator {} threw or returned null; the tool failure is left untranslated",
                mapper.findTranslator(failure.getClass()).getClass().getName());
    }

    /**
     * Walks {@code failure} and at most eight of its causes, stopping at a cycle, and returns the first recognized
     * exception: a too-many-requests, rate-limit-unavailable, resilience timeout or resilience unavailable failure,
     * or, when {@code recognizeToolError} is set, an {@link McpToolErrorException}.
     *
     * @param failure the failure to classify
     * @param recognizeToolError whether an {@link McpToolErrorException} is recognized; only for invocation failures
     * @return the nearest recognized exception, or {@code null} when none is within reach
     */
    static @Nullable Throwable nearestRecognized(Throwable failure, boolean recognizeToolError) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = failure;
        for (int hop = 0; current != null && hop <= MAX_CAUSE_HOPS; hop++) {
            if (!visited.add(current)) {
                break;
            }
            if (current instanceof TooManyRequestsException
                    || current instanceof RateLimitUnavailableException
                    || current instanceof ResilienceTimeoutException
                    || current instanceof ResilienceUnavailableException
                    || (recognizeToolError && current instanceof McpToolErrorException)) {
                return current;
            }
            current = current.getCause();
        }
        return null;
    }

    /**
     * How a failed invocation is answered.
     *
     * @param toolErrorResult the error result to answer on the handler-result path, or {@code null} when the
     *     failure takes the internal fallback
     * @param failure the failure the internal fallback classifies: the translated one, or the original when it was
     *     not translated
     */
    record Resolution(@Nullable McpToolResult<?> toolErrorResult, Throwable failure) {}
}
