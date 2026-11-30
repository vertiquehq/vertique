// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.mcp.tool;

/**
 * Answers a tools/call with a tool error result: a text-only one whose text is this exception's message, or the
 * given error result exactly as if the handler had returned it. Everything in it reaches the AI client verbatim,
 * so it must be fixed text or values that are safe to show it.
 *
 * <p>Recognized only when a tool invocation throws it or its future fails with it, directly or as a cause found
 * within the server's bounded cause walk; anywhere else in a call it is an ordinary internal failure. The cause is
 * never written to the wire.
 */
public class McpToolErrorException extends RuntimeException {

    private final McpToolResult<?> errorResult;

    /**
     * Creates a tool error answered by a text-only error result carrying {@code safeMessage}.
     *
     * @param safeMessage the fixed text returned to the AI client
     * @throws IllegalArgumentException if {@code safeMessage} is null or blank
     */
    public McpToolErrorException(String safeMessage) {
        super(requireSafeMessage(safeMessage));
        this.errorResult = McpToolResult.error(safeMessage);
    }

    /**
     * Creates a tool error answered by a text-only error result carrying {@code safeMessage}.
     *
     * @param safeMessage the fixed text returned to the AI client
     * @param cause the internal failure, kept for diagnostics only
     * @throws IllegalArgumentException if {@code safeMessage} is null or blank
     */
    public McpToolErrorException(String safeMessage, Throwable cause) {
        super(requireSafeMessage(safeMessage), cause);
        this.errorResult = McpToolResult.error(safeMessage);
    }

    /**
     * Creates a tool error answered by {@code errorResult}, exactly as if the handler had returned it.
     *
     * @param errorResult the error result returned to the AI client
     * @throws IllegalArgumentException if {@code errorResult} is null or its isError() is false
     */
    public McpToolErrorException(McpToolResult<?> errorResult) {
        super((String) null);
        this.errorResult = requireErrorResult(errorResult);
    }

    /**
     * Creates a tool error answered by {@code errorResult}, exactly as if the handler had returned it.
     *
     * @param errorResult the error result returned to the AI client
     * @param cause the internal failure, kept for diagnostics only
     * @throws IllegalArgumentException if {@code errorResult} is null or its isError() is false
     */
    public McpToolErrorException(McpToolResult<?> errorResult, Throwable cause) {
        super(null, cause);
        this.errorResult = requireErrorResult(errorResult);
    }

    /**
     * The result to answer with: the given one, or McpToolResult.error(message).
     *
     * @return the error result this exception answers the call with
     */
    public McpToolResult<?> errorResult() {
        return errorResult;
    }

    private static String requireSafeMessage(String safeMessage) {
        if (safeMessage == null || safeMessage.isBlank()) {
            throw new IllegalArgumentException("safeMessage must not be null or blank");
        }
        return safeMessage;
    }

    private static McpToolResult<?> requireErrorResult(McpToolResult<?> errorResult) {
        if (errorResult == null || !errorResult.isError()) {
            throw new IllegalArgumentException("errorResult must be a non-null error result");
        }
        return errorResult;
    }
}
