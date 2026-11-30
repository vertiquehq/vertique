// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.tool;

import dev.vertique.core.failure.ContextAwareFailureTranslator;
import dev.vertique.core.failure.FailureMapper;
import dev.vertique.core.failure.FailureTranslator;

/**
 * Translates a tool invocation's failure before the server classifies it. Assembled once at startup from every
 * {@link McpExceptionMapperCustomizer}; a later registration for the same class replaces an earlier one.
 * Applies only to an invocation that throws or whose future fails, never to a {@code VirtualMachineError}. The
 * {@code context} passed to a {@link ContextAwareFailureTranslator} is the tool name.
 *
 * <p>A translator matches the failure's own class or its nearest registered superclass, never one of its causes.
 * No translation is pre-registered: every entry comes from an application's customizers.
 *
 * @see McpExceptionMapperCustomizer
 * @see McpToolErrorException
 */
public class McpExceptionMapper extends FailureMapper {

    /** Creates an empty mapper; the server fills it from the contributed customizers. */
    public McpExceptionMapper() {}

    @Override
    public <T extends Throwable> McpExceptionMapper on(Class<T> type, FailureTranslator<T> translator) {
        super.on(type, translator);
        return this;
    }

    @Override
    public <T extends Throwable> McpExceptionMapper on(Class<T> type, ContextAwareFailureTranslator<T> translator) {
        super.on(type, translator);
        return this;
    }
}
