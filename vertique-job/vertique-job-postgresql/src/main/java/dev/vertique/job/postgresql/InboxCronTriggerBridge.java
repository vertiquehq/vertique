// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import dev.vertique.db.DbSchemas;
import dev.vertique.db.postgresql.PgTableNames;
import dev.vertique.inboxoutbox.InboxResult;
import dev.vertique.inboxoutbox.InboxService;
import io.vertx.core.Future;
import io.vertx.sqlclient.SqlClient;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** {@link CronTriggerBridge} over {@link InboxService}. The only store-side class that links the Inbox API. */
final class InboxCronTriggerBridge implements CronTriggerBridge {

    /** Placement name of the Inbox migration instance, whose schema mapping applies to the Inbox table. */
    private static final String INBOX_INSTANCE_NAME = "inbox-outbox";

    /** Fixed prefix of the Inbox source; the configured namespace follows it. */
    private static final String SOURCE_PREFIX = "vertique.job.cron.trigger.v1.";

    private final InboxService inbox;
    private final String source;
    private final String sqlCheckSelect;
    private final String sqlCheckInsert;
    private final String sqlCheckUpdate;

    /**
     * Creates the bridge.
     *
     * @param inbox     the Inbox service, which must support reference processing on a caller's transaction
     * @param schemas   the schema placement the Inbox table is mapped with
     * @param namespace the namespace of this logical job store, identical on all its nodes
     */
    InboxCronTriggerBridge(InboxService inbox, DbSchemas schemas, String namespace) {
        this.inbox = Objects.requireNonNull(inbox, "inbox must not be null");
        this.source = SOURCE_PREFIX + namespace;
        String table = PgTableNames.qualify(schemas, INBOX_INSTANCE_NAME, "inbox");
        this.sqlCheckSelect = "SELECT message_id, source, result_id FROM " + table + " WHERE FALSE";
        this.sqlCheckInsert =
                "INSERT INTO " + table + " (message_id, source) SELECT NULL::varchar, NULL::varchar WHERE FALSE";
        this.sqlCheckUpdate = "UPDATE " + table + " SET result_id = result_id WHERE FALSE";
    }

    @Override
    public Future<Void> verifyAccess(SqlClient tx) {
        return tx.query(sqlCheckSelect)
                .execute()
                .compose(ignored -> tx.query(sqlCheckInsert).execute())
                .compose(ignored -> tx.query(sqlCheckUpdate).execute())
                .mapEmpty();
    }

    @Override
    public Future<Claim> processOnce(String messageId, SqlClient tx, Supplier<Future<UUID>> work) {
        return inbox.<UUID>processOnce(messageId, source, tx, work, UUID::toString)
                .<Claim>map(result -> switch (result) {
                    // value() is read only on the processed variant; a duplicate has none.
                    case InboxResult.Processed<UUID> processed -> new Claim.Created(processed.value());
                    case InboxResult.Duplicate<UUID> duplicate -> new Claim.Recorded(duplicate.resultId());
                });
    }
}
