// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.engine.executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.vertique.workflow.engine.spi.QueueCounts;
import dev.vertique.workflow.engine.spi.WorkflowCommandRepository;
import dev.vertique.workflow.executor.WorkflowExecutorEvent;
import dev.vertique.workflow.executor.WorkflowExecutorEvent.CommandQueueSampled;
import dev.vertique.workflow.executor.WorkflowExecutorEvent.QueueSnapshot;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class StuckReporterTest {

    @ParameterizedTest(name = "{0} of each count")
    @ValueSource(longs = {0, 3})
    @DisplayName("a sample is reported as a count sample, then as a snapshot without a usage")
    @SuppressWarnings("unchecked")
    void reportsTheCountSampleThenTheSnapshot(long count) {
        // Given a reporter whose queue read returns the same count in every field
        WorkflowCommandRepository<SqlClient> commands = mock(WorkflowCommandRepository.class);
        when(commands.countQueue(anyLong()))
                .thenReturn(Future.succeededFuture(new QueueCounts(count, count + 1, count + 2, count + 3)));
        List<WorkflowExecutorEvent> received = new CopyOnWriteArrayList<>();
        StuckReporter reporter = new StuckReporter(commands, 60, ExecutorEvents.to(Set.of(received::add)));

        // When it samples
        assertThat(reporter.sampleIfDue().succeeded()).isTrue();

        // Then the observers see the count sample first, then the same counts as a snapshot with a zero usage
        assertThat(received)
                .containsExactly(
                        new CommandQueueSampled(count, count + 1, count + 2, count + 3),
                        new QueueSnapshot(count, count + 1, count + 2, count + 3, 0));
    }
}
