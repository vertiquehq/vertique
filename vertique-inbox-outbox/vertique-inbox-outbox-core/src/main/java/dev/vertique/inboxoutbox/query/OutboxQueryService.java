// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.inboxoutbox.query;

import dev.vertique.db.query.PageCursor;
import dev.vertique.db.query.PagedResult;
import dev.vertique.security.scope.ScopeGrants;
import io.vertx.core.Future;
import java.util.Optional;

/**
 * Read-only view of the outbox for trusted in-process code, such as administration adapters: list entries by
 * state and other filters, read one entry, and read its stored content.
 *
 * <p>The service performs no authorization and takes no caller. It filters on an entry's scope key only when
 * {@link OutboxQuery#visibleTo()} is set, whether from caller grants or from a selection made with
 * {@link OutboxQuery#withScopeKey(String)} or {@link OutboxQuery#withScopeKeys(java.util.Set)}, and an
 * implementation of {@code list} must honour it; {@code getById},
 * {@code getPayload} and the operations do not check scope, so an adapter checks an entry with
 * {@link ScopeGrants#permits(String)} before it reads or changes it. Stored
 * carrier, security and context metadata are never returned. Retrying and discarding entries is
 * {@link dev.vertique.inboxoutbox.ops.OutboxOperations}.
 *
 * <p>Database failures leave the service as {@link dev.vertique.inboxoutbox.exception.InboxOutboxPersistenceException}
 * whose message carries no SQL, driver text or payload.
 */
public interface OutboxQueryService {

    /** Largest page size {@link #list} accepts. */
    int MAX_PAGE_SIZE = 200;

    /** Page size to use when the caller has no preference. */
    int DEFAULT_PAGE_SIZE = 50;

    /**
     * Lists the entries that match {@code query}, one keyset page at a time, in the query's {@link OutboxSort}
     * order.
     *
     * <p>A listing reads each page from the live table, so an entry that changes state between two pages can
     * appear on neither or on both. The cursor holds only a position: the query is applied as given, so a caller
     * pages consistently by sending the same query with each cursor. An adapter that hands cursors to clients
     * protects them with a {@code CursorCodec}; the query and its {@code visibleTo} come from each request.
     *
     * @param query  the filters and order
     * @param cursor the page to read; {@code PageCursor.first(DEFAULT_PAGE_SIZE)} for the first page, with a page
     *               size from 1 to {@link #MAX_PAGE_SIZE}
     * @return the page of summaries and the tokens of the neighbouring pages; fails with a
     *         {@link dev.vertique.core.exception.ValidationException} for an absent argument, a page size out of
     *         range, or a cursor that is not shaped like an outbox listing cursor
     */
    Future<PagedResult<OutboxEntrySummary>> list(OutboxQuery query, PageCursor cursor);

    /**
     * Reads one entry, in any state.
     *
     * @param entryId identifier of the entry; positive
     * @return the entry, or empty when there is none; fails with a
     *         {@link dev.vertique.core.exception.ValidationException} for a non-positive id
     */
    Future<Optional<OutboxEntryDetail>> getById(long entryId);

    /**
     * Reads the stored payload, application headers and last error text of one entry, in any state. This is the read
     * that exposes entry content: the error text can quote payload fragments, so it is returned here and not by
     * {@link #getById(long)}.
     *
     * <p>The size check and the read are one statement, so a value above {@link OutboxQueryConfig#maxPayloadBytes()}
     * is never transferred. An entry whose content is too large fails the whole call, and its error text is not
     * returned either.
     *
     * @param entryId identifier of the entry; positive
     * @return the content, or empty when there is no such entry; fails with an
     *         {@link OutboxPayloadTooLargeException} when the content exceeds the limit
     */
    Future<Optional<OutboxEntryPayload>> getPayload(long entryId);
}
