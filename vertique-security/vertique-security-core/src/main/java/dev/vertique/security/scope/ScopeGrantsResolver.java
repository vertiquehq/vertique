// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.security.scope;

import io.vertx.core.Future;

/**
 * Resolves scope membership once per live administration request after the operation is authorized.
 * An application binding replaces the default entirely. Bound external lookups and report unavailability
 * with a failed future.
 *
 * <p>Complete on the calling Vert.x context. When adapting an external asynchronous API, arrange
 * for both success and failure to return to that context before handing control back to the caller.
 * Never use a failed lookup as permission to access all scopes.
 */
@FunctionalInterface
public interface ScopeGrantsResolver {
    /**
     * @param request verified inputs from the current request
     * @return a non-null future containing non-null grants or a resolution failure
     */
    Future<ScopeGrants> resolve(ScopeGrantsRequest request);
}
