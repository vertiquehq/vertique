// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.http.client;

import java.net.URI;

/**
 * The caller's binding of one call to its final send, set with
 * {@link CallOptions#dispatchPolicy(HttpDispatchPolicy)}. It applies to the single request the call
 * makes, whether the call is an {@link HttpClient#execute execute} or a {@link HttpClient#stream stream}.
 *
 * <p>The client reads {@link #expectedMethod()} and {@link #expectedUri()} once, when the call starts.
 * After the request interceptors and the egress rules have run, and before the credential source is
 * asked, it compares the request's final method and exact URI, with the raw path and query as written,
 * to those values and refuses any difference. The call may make no other request and follow no
 * redirect.
 *
 * <p>After the credentials were applied, the connection was acquired and the call is still neither
 * cancelled nor past its attempt deadline, the client calls {@link #claim()} once on the call's own
 * context. Nothing is written when the claim returns {@code false} or throws, and the refused claim is
 * never retried. After a successful claim it opens {@link #openScope()}, submits the request and closes
 * the scope in a {@code finally} block. A scope that cannot be opened or closed is only a diagnostic:
 * the submission is neither prevented nor repeated.
 *
 * <p>Expectations are read on the initiating thread. The claim and scope callbacks run on the call's
 * Vert.x context even if the request was built elsewhere. No callback may block. The client handles
 * {@code Exception}, {@code LinkageError}, {@code AssertionError} and {@code StackOverflowError} at
 * the policy boundary. A linkage failure in a scope callback is reported at error level at a limited rate.
 */
public interface HttpDispatchPolicy {

    /**
     * The method the request must have, for example {@code POST}. Read once when the call starts.
     *
     * @return the method name, not blank
     */
    String expectedMethod();

    /**
     * The exact absolute {@code http} or {@code https} URI the request must have, without user
     * information or fragment. Its raw path and query are compared as written. Read once when the call
     * starts.
     *
     * @return the URI
     */
    URI expectedUri();

    /**
     * Authorizes the write of the request and consumes that authorization. Called at most once per call,
     * immediately before the request is submitted.
     *
     * @return {@code true} to submit the request; {@code false} fails the call without writing
     */
    boolean claim();

    /**
     * Opens the scope that is active while the request is submitted, for example one that carries the
     * parent of a local trace span. It is closed right after the submission, on the same thread.
     *
     * @return the handle that restores what the scope changed
     */
    AutoCloseable openScope();
}
