// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgDbExceptionMapper;
import dev.vertique.db.postgresql.PgSqlRepository;
import dev.vertique.db.postgresql.PgTableNames;
import dev.vertique.job.JobQueueBucket;
import dev.vertique.job.JobQueueProbe;
import dev.vertique.job.JobQueueSample;
import io.vertx.core.Future;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * PostgreSQL implementation of {@link JobQueueProbe}.
 *
 * <p>Each sample is one aggregate statement over the {@code job_executions} table of the {@code job} instance,
 * grouped in the database into the requested names and the overflow bucket. It runs in a short read-only
 * transaction with a transaction-local {@code statement_timeout} of at most one second; a shorter positive timeout
 * configured for the connection is kept. The timeout bounds statement execution, not the wait for a pooled
 * connection. A failure is translated by the {@link PgDbExceptionMapper} after the transaction is rolled back.
 *
 * <p>The work of one sample is proportional to the entries the aggregate has to visit, so a large backlog makes a
 * sample more expensive and can make it time out.
 */
public class PgJobQueueProbe extends PgSqlRepository implements JobQueueProbe {

    /**
     * Lowers the statement timeout of the current transaction to one second, keeping a shorter positive limit.
     * {@code pg_settings.setting} holds the value in milliseconds, the parameter's base unit, and {@code 0} means
     * unlimited.
     */
    static final String SQL_STATEMENT_BUDGET = """
            SELECT set_config(
                'statement_timeout',
                CASE WHEN setting::bigint > 0 AND setting::bigint < 1000 THEN setting ELSE '1000' END,
                true)
            FROM pg_settings
            WHERE name = 'statement_timeout'
            """;

    private final String sqlSample;

    /**
     * Creates the probe.
     *
     * @param pool            the PostgreSQL connection pool
     * @param exceptionMapper the PostgreSQL failure mapper for exception translation
     * @param schemas         the schema placement shared with the migrations; never {@code null}
     * @throws IllegalArgumentException if the schema mapped for the job instance is not a valid single-segment
     *                                  PostgreSQL schema name
     */
    public PgJobQueueProbe(io.vertx.sqlclient.Pool pool, PgDbExceptionMapper exceptionMapper, DbSchemas schemas) {
        super(pool, exceptionMapper);
        // The clock row keeps the timestamp in the result when no row is due.
        this.sqlSample =
                """
                WITH clock AS (SELECT statement_timestamp() AS as_of)
                SELECT clock.as_of, grouped.bucket, grouped.due, grouped.oldest_due_at
                FROM clock
                LEFT JOIN (
                    SELECT CASE WHEN queue = ANY($1::text[]) THEN queue ELSE 'other' END AS bucket,
                           COUNT(*) AS due,
                           MIN(scheduled_at) AS oldest_due_at
                    FROM %s
                    WHERE job_type = 'DELAYED'
                      AND state = 'ENQUEUED'
                      AND scheduled_at <= statement_timestamp()
                    GROUP BY 1
                ) grouped ON TRUE
                """.formatted(PgTableNames.qualify(schemas, JobMigrationsModule.INSTANCE_NAME, "job_executions"));
    }

    @Override
    public Future<JobQueueSample> sample(Set<String> namedQueues) {
        Set<String> names;
        try {
            names = JobQueueProbe.requireQueueNames(namedQueues);
        } catch (IllegalArgumentException | NullPointerException e) {
            return Future.failedFuture(e);
        }
        return transaction()
                .readOnly()
                .execute("Job queue sample failed", conn -> conn.query(SQL_STATEMENT_BUDGET)
                        .execute()
                        .compose(ignored ->
                                conn.preparedQuery(sqlSample).execute(Tuple.of((Object) names.toArray(String[]::new)))))
                .map(rows -> toSample(names, rows));
    }

    private static JobQueueSample toSample(Set<String> names, RowSet<Row> rows) {
        Map<String, JobQueueBucket> buckets = new HashMap<>();
        Instant asOf = null;
        for (Row row : rows) {
            asOf = row.getOffsetDateTime("as_of").toInstant();
            String bucket = row.getString("bucket");
            if (bucket != null) {
                buckets.put(
                        bucket,
                        new JobQueueBucket(
                                row.getLong("due"),
                                row.getOffsetDateTime("oldest_due_at").toInstant()));
            }
        }
        JobQueueBucket empty = new JobQueueBucket(0, null);
        names.forEach(name -> buckets.putIfAbsent(name, empty));
        buckets.putIfAbsent(OTHER, empty);
        return new JobQueueSample(asOf, buckets);
    }
}
