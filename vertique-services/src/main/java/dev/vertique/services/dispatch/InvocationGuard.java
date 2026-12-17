// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.services.dispatch;

import io.vertx.core.Future;
import java.util.function.Supplier;

/**
 * Local dispatch infrastructure that controls entry to one service invocation.
 *
 * <p>A trusted local sender may attach a guard under this type's fully qualified name in
 * the dispatch metadata. The invoker consults the same guard inside every policy attempt.
 * The guard can defer or refuse entry and observe completion of the underlying method even
 * when a timeout has already settled the policy result. Never serialize or propagate this
 * capability to another dispatch.
 */
@FunctionalInterface
public interface InvocationGuard {
    /**
     * Invokes the supplied method at most once on its original dispatch context, or returns
     * a failed future without invoking it. Implementations must arbitrate concurrent attempts.
     *
     * @param work the underlying method, including its original asynchronous completion
     * @return the guarded result
     */
    Future<Object> invoke(Supplier<Future<Object>> work);

    /**
     * Closes entry when the policy settles, before error recovery or reply. Guards with
     * deferred entry must atomically prevent any pending attempt from starting. A method
     * that already entered retains its authority until its own future settles.
     */
    default void close() {}
}
