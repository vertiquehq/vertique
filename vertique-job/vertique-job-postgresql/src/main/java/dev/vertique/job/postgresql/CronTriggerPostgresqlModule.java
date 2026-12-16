// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.job.postgresql;

import dagger.BindsOptionalOf;
import dagger.Module;
import dagger.Provides;
import dev.vertique.core.exception.ConfigurationException;
import dev.vertique.db.DbSchemas;
import dev.vertique.inboxoutbox.InboxService;
import jakarta.inject.Singleton;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Opt-in Dagger module that enables manual triggers of administered cron jobs on PostgreSQL.
 *
 * <p>A manual admission records its execution id in the Inbox table, in the same transaction as the execution and the
 * schedule revision. Install this module together with {@code dev.vertique:vertique-inbox-outbox-core} on the classpath
 * and an {@link InboxService} binding that supports result references on a caller's transaction, over the same database
 * as the job tables. The Inbox table is resolved with the schema mapped for the {@code inbox-outbox} instance. Pause and
 * resume need only {@link CronControlPostgresqlModule}, which this module includes.
 *
 * <p>The Inbox source namespace is {@code default} unless the component binds a {@link Namespace}. Bind a distinct, stable namespace for each logical job store that shares an Inbox table, with the
 * same value on all nodes of that store.
 */
@Module(includes = CronControlPostgresqlModule.class)
public abstract class CronTriggerPostgresqlModule {

    /**
     * The stable Inbox namespace shared by all nodes of one logical Jobs store.
     *
     * @param value 1 to 64 ASCII letters, digits, underscores or hyphens
     */
    public record Namespace(String value) {
        private static final Pattern VALID = Pattern.compile("[A-Za-z0-9_-]{1,64}");

        /** Rejects a name that cannot identify a reserved trigger source. */
        public Namespace {
            if (value == null || !VALID.matcher(value).matches()) {
                throw new ConfigurationException(
                        "The cron trigger namespace must be 1 to 64 ASCII letters, digits, underscores or hyphens");
            }
        }
    }

    /**
     * Declares the optional namespace binding.
     *
     * @return the namespace, if the component binds one
     */
    @BindsOptionalOf
    abstract Namespace cronTriggerNamespace();

    /**
     * Provides the Inbox-backed trigger bridge.
     *
     * @param inbox     the Inbox service
     * @param schemas   the optional schema placement shared with the Inbox tables
     * @param namespace the optional source namespace; {@code default} when unbound
     * @return the bridge
     */
    @Provides
    @Singleton
    static CronTriggerBridge cronTriggerBridge(
            InboxService inbox, Optional<DbSchemas> schemas, Optional<Namespace> namespace) {
        return new InboxCronTriggerBridge(
                inbox,
                schemas.orElseGet(DbSchemas::empty),
                namespace.map(Namespace::value).orElse("default"));
    }
}
