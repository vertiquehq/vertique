// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.dsl;

import dev.vertique.workflow.ops.ServiceFailure;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Records the operations of one {@link WorkflowStep}. Workflow supplies the context for the
 * duration of {@link WorkflowStep#contribute} on its calling thread. All arguments are required.
 * A successor names another local operation or an exit prefixed by {@code @}. Names and decision
 * labels match {@code [A-Za-z][A-Za-z0-9_-]{0,63}}. The local name {@code reply} is reserved.
 *
 * @param <S> the workflow state type
 */
public interface WorkflowStepContext<S> {
    /**
     * Bind a named exit to a top-level host step. Exceptions thrown by this callback propagate
     * and are fatal to the enclosing operation; processing does not continue.
     *
     * @param name exit name without the prefix
     * @param targetStepId host step id, possibly declared later
     */
    void exit(String name, String targetStepId);

    /**
     * Declare an immediate-reply service call and its wait. Exceptions thrown by this callback
     * propagate and are fatal to the enclosing operation; processing does not continue.
     *
     * @param <P> request type
     * @param <R> success reply type
     * @param local local operation name
     * @param targetId registered service target
     * @param request builds the request from state
     * @param replyType success payload class
     * @param applyReply updates state on success
     * @param success success successor
     * @param applyFailure updates state on service failure
     * @param failure failure successor
     * @param timeout positive wait duration
     * @param onTimeout updates state on expiry
     * @param expired timeout successor
     */
    <P, R> void call(
            String local,
            String targetId,
            Function<S, P> request,
            Class<R> replyType,
            BiFunction<S, R, S> applyReply,
            String success,
            BiFunction<S, ServiceFailure, S> applyFailure,
            String failure,
            Duration timeout,
            Function<S, S> onTimeout,
            String expired);

    /**
     * Route by a declared label. Exceptions thrown by this callback propagate and are fatal to
     * the enclosing operation; processing does not continue.
     *
     * @param local local operation name
     * @param select returns a label at execution time
     * @param routes nonempty label-to-successor map, copied immediately
     */
    void decide(String local, Function<S, String> select, Map<String, String> routes);

    /**
     * Wait for a fixed duration. Exceptions thrown by this callback propagate and are fatal to
     * the enclosing operation; processing does not continue.
     *
     * @param local local operation name
     * @param delay positive delay
     * @param next successor
     */
    void timer(String local, Duration delay, String next);

    /**
     * Wait until a state-derived instant. Exceptions thrown by this callback propagate and are
     * fatal to the enclosing operation; processing does not continue.
     *
     * @param local local operation name
     * @param fireAt derives the instant from state at execution time
     * @param next successor
     */
    void timerAt(String local, Function<S, Instant> fireAt, String next);
}
