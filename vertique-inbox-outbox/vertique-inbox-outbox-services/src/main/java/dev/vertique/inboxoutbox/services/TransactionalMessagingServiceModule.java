// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.services;

import dagger.BindsOptionalOf;
import dagger.Module;
import dagger.Provides;
import dagger.multibindings.ElementsIntoSet;
import dagger.multibindings.IntoSet;
import dev.vertique.inboxoutbox.ClaimScope;
import dev.vertique.inboxoutbox.DeadlineConsumer;
import dev.vertique.inboxoutbox.DeadlineHandler;
import dev.vertique.inboxoutbox.OutboxDestinationHandler;
import dev.vertique.inboxoutbox.OutboxOutcomeConsumer;
import dev.vertique.logging.LoggingContextModule;
import jakarta.inject.Singleton;
import java.util.Optional;
import java.util.Set;

/**
 * Dagger module that registers the {@link ServiceOutboxDestinationHandler} as an
 * {@link OutboxDestinationHandler} contribution for {@link dev.vertique.inboxoutbox.DestinationType#SERVICE}
 * outbox entries.
 *
 * <p>The handler declares its own {@link dev.vertique.inboxoutbox.ClaimScope} via
 * {@link ServiceOutboxDestinationHandler#claimScope()}, so this module does not need to contribute
 * a separate target-id multibinding.
 *
 * <p>Include this module in your Dagger component alongside
 * {@link dev.vertique.inboxoutbox.TransactionalMessagingModule} and the PostgreSQL persistence
 * module to enable event bus service dispatch via the transactional outbox:
 *
 * <pre>{@code
 * @Component(modules = {
 *     TransactionalMessagingModule.class,
 *     TransactionalMessagingPostgresqlModule.class,
 *     TransactionalMessagingServiceModule.class,
 *     DispatchModule.class,
 *     ...
 * })
 * public interface AppComponent { ... }
 * }</pre>
 */
@Module(includes = {dev.vertique.context.ContextRuntimeModule.class, LoggingContextModule.class})
public abstract class TransactionalMessagingServiceModule {

    @BindsOptionalOf
    abstract OutboxOutcomeConsumer outcomeConsumer();

    /**
     * Contributes the {@link ServiceOutboxDestinationHandler} to the set of registered
     * {@link OutboxDestinationHandler} implementations.
     *
     * @param handler the singleton handler instance provided by Dagger
     * @return the handler, contributed into the multibinding set
     */
    @Provides
    @IntoSet
    static OutboxDestinationHandler serviceHandler(ServiceOutboxDestinationHandler handler) {
        return handler;
    }

    /**
     * Supplies the framework's own handler for the reserved deadline destination type, once, when the outcome
     * consumer is a {@link DeadlineConsumer} and at least one registered operation is ready for it; otherwise the
     * set is empty.
     *
     * <p>The relay deployment accepts a handler for the reserved type only when it is a member of this set, so an
     * application's own deadline handler is refused at startup.
     *
     * @param handler  the ordinary service handler
     * @param consumer the optional outcome consumer
     * @return the framework's reserved handler, or nothing
     */
    @Provides
    @Singleton
    @ElementsIntoSet
    @DeadlineConsumer.Framework
    static Set<DeadlineHandler> frameworkDeadlineHandlers(
            ServiceOutboxDestinationHandler handler, Optional<OutboxOutcomeConsumer> consumer) {
        if (!(consumer.orElse(null) instanceof DeadlineConsumer)) return Set.of();
        DeadlineHandler companion = handler.deadlineHandler();
        if (companion.claimScope() instanceof ClaimScope.Destinations scope
                && !scope.claimableTargets().get().isEmpty()) return Set.of(companion);
        return Set.of();
    }

    /**
     * Registers the framework's reserved handler, when there is one, beside the ordinary service handler.
     *
     * @param frameworkHandlers the framework's reserved handlers
     * @return the same instances, contributed into the destination handler set
     */
    @Provides
    @ElementsIntoSet
    static Set<OutboxDestinationHandler> deadlineHandler(
            @DeadlineConsumer.Framework Set<DeadlineHandler> frameworkHandlers) {
        return Set.copyOf(frameworkHandlers);
    }
}
