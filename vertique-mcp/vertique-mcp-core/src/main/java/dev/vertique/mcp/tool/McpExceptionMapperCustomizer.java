// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.tool;

/**
 * Contributes translations to {@link McpExceptionMapper}. Contribute with {@code @Provides @IntoSet}; applied in
 * {@link dev.vertique.core.extension.OrderedExtension} order, a later customizer winning for the same class.
 * Translate to {@link McpToolErrorException} to answer the call with a tool error result. Translators match the
 * failure's own class or a superclass, never its causes; translate the exception the tool throws. Build the message
 * from fixed text, never from {@code getMessage()}.
 * Translators run on the event loop and must not block. A translator that throws or returns {@code null} leaves
 * the failure untranslated. The translation context is the tool name. Exceptions thrown by this callback
 * propagate and are fatal to the enclosing operation; processing does not continue.
 *
 * <p>Customizers are sorted by phase, then {@link #priority()}, then {@link #orderKey()}, and applied once at
 * startup; each one's registrations land on top of the preceding ones, so the customizer that sorts later wins.
 *
 * <p>Example contribution from an application module:
 * <pre>{@code
 * @Provides @IntoSet
 * static McpExceptionMapperCustomizer outOfStock() {
 *     return mapper -> mapper.on(OutOfStockException.class, e -> new McpToolErrorException("Out of stock"));
 * }
 * }</pre>
 */
@FunctionalInterface
public interface McpExceptionMapperCustomizer extends dev.vertique.core.extension.OrderedExtension {

    /**
     * Registers translations on the server's mapper.
     *
     * @param mapper the mapper to customize
     */
    void customize(McpExceptionMapper mapper);
}
