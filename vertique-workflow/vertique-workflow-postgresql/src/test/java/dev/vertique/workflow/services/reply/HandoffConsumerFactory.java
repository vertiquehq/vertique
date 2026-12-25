// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.services.reply;

import dev.vertique.context.InboundExecutionContextScope;
import dev.vertique.core.context.ContextHolder;
import dev.vertique.inboxoutbox.OutboxOutcomeConsumer;
import dev.vertique.workflow.config.WorkflowRecordingConfig;
import dev.vertique.workflow.ops.RelayedSignals;
import dev.vertique.workflow.ops.ReplyOutcomeObserver;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.SqlClient;
import jakarta.inject.Provider;
import java.util.Set;

/**
 * Test-only bridge into this package: builds the actual reply consumer over a pool the test chooses, so that a proof
 * can route only the consumer's transactions through a controllable connection while the relay, the executor and the
 * test's own observations keep their direct connections.
 *
 * <p>The consumer is created exactly as the module that binds it creates it, through its one constructor.
 */
public final class HandoffConsumerFactory {

    private HandoffConsumerFactory() {}

    /**
     * Creates the actual consumer.
     *
     * @param signals   the relayed signal operations of the workflow engine
     * @param pool      the pool whose transactions the consumer uses
     * @param vertx     the Vert.x instance
     * @param scope     installs the dispatch context of a consumer call
     * @param observers the reply outcome observers
     * @param holder    the context holder
     * @param recording the recording configuration
     * @return the consumer, typed as the outcome consumer the relay and the service handler are built with
     */
    public static OutboxOutcomeConsumer create(
            Provider<RelayedSignals<SqlClient>> signals,
            Pool pool,
            Vertx vertx,
            InboundExecutionContextScope scope,
            Set<ReplyOutcomeObserver> observers,
            ContextHolder holder,
            WorkflowRecordingConfig recording) {
        return new WorkflowReplyConsumer(signals, pool, vertx, scope, observers, holder, recording);
    }
}
