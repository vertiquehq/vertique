<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# DB Core Module

> **Status:** Stable
> **Package:** `dev.vertique.db` (+ `.exception`, `.query`)
> **Artifact:** `vertique-db-core`
> **Depends on:** core

`vertique-db-core` is the vendor-neutral data-access surface for Vertique. It supplies the
repository base types, the fluent query and pagination builders, the typed `DataAccessException`
hierarchy with its hierarchy-aware translator, transaction and savepoint semantics, connection-pool
configuration, optional schema-placement metadata, and the migration contract — all against `io.vertx:vertx-sql-client` interfaces with
no driver dependency.

It is not a runnable data layer on its own. A vendor artifact such as
`dev.vertique:vertique-db-postgresql` supplies the driver, the `Pool`, the dialect-specific query
builders, and the SQL-state translations; `dev.vertique:vertique-db-flyway` supplies a
`MigrationRunner`. Application repositories extend the vendor's repository base class, not the one
here.

---

## When To Use It

Install `DbModule` alongside a vendor module whenever the application talks to a SQL database
through the Vert.x SQL client.

| Pairing | Supplies |
|---|---|
| `dev.vertique:vertique-db-postgresql` | The PostgreSQL driver, `Pool`, `PgSqlRepository`, `PgDbExceptionMapper`, `PgLockMode` |
| `dev.vertique:vertique-db-flyway` | A Flyway-backed `MigrationRunner`, including opt-in named instances with one migration history per module |

Depend on this artifact alone — without a vendor module — when a module needs only the DB-agnostic
types: the exception hierarchy, `PageCursor`/`PagedResult`, `OrderKey`, or the `MigrationRunner`
interface. It pulls in no driver and opens no connections.

---

## Core Concepts

**Repositories are the unit of composition.** `SqlRepository` exposes the pool, the exception
mapper, three query-builder factories, and the transaction entry point. An application repository
extends the vendor's `AbstractSqlRepository` subclass, injects a `Pool` and a vendor
`DbExceptionMapper`, and exposes domain methods returning `Future<T>`.

**Every builder terminal translates its own failures.** The query, pagination, transaction, and
`withConnection` paths all route driver exceptions through the repository's `DbExceptionMapper`
before failing the future. Application code sees typed `DataAccessException` subtypes — or whatever
a custom translator returns — never a raw `PgException`.

**Two pagination models, deliberately not interchangeable.** Keyset (`PagedQuery`) seeks by sort-key
comparison and is O(1) at any depth, but only supports next/previous navigation. Offset
(`OffsetPagedQuery`) supports random page access and reports a total count, at the cost of a
`COUNT(*)` and degrading performance at deep offsets. Both refuse to accept `ORDER BY`, `LIMIT`, or
`OFFSET` in the base SQL — the builder appends them.

**Cursor tokens are opaque, not secret.** A `PageCursor` token is Base64URL-encoded JSON carrying
the boundary row's keyset values, page size, and direction. It is neither signed nor encrypted, so
anything you sort by is readable by the client. Do not put confidential values in an order key.
(`dev.vertique:vertique-rest-core` offers an HMAC-signed `CursorCodec` for its own REST-level cursor
types when tamper-evidence is required.)

**Identifiers are validated, values are bound.** Parameters always travel as `Tuple` placeholders.
Column names — the one place a string reaches SQL — go through `SqlIdentifier` at construction time
and are quoted again by vendor builders during composition.

**Schema placement is optional metadata, read with the pool configuration.** The `db.schemas` setting
maps a placement name (`job`, `workflow`, or any name an application picks) to a schema name. It is
the typed `DbPoolConfig.schemas()` and `DbModule` exposes it as `DbSchemas`; framework adapters, the migration runner and application code read the
same value, so migrations and queries agree on where a module's tables live. Without an entry,
SQL stays unqualified and tables resolve through the connection's default schema. This module stores
the names verbatim and applies no vendor identifier rules — those belong to the vendor module.

---

## Key Classes

### `SqlRepository`

The repository contract.

```java
public interface SqlRepository {

    Pool pool();
    DbExceptionMapper exceptionMapper();

    <T> Query.Builder<T, ?> query();
    default <T> Query.Builder<T, ?> query(String sql);

    <T> PagedQuery.Builder<T, ?> pagedQuery();
    default <T> PagedQuery.Builder<T, ?> pagedQuery(String sql);

    <T> OffsetPagedQuery.Builder<T, ?> offsetPagedQuery();
    default <T> OffsetPagedQuery.Builder<T, ?> offsetPagedQuery(String sql);

    TransactionBuilder transaction();

    <T> Future<T> withConnection(Function<SqlClient, Future<T>> fn);
}
```

`AbstractSqlRepository` implements everything except the three builder factories, which a vendor
subclass supplies so the builders emit the right placeholder and row-comparison syntax. Extend the
vendor subclass:

```java
@Singleton
public class ItemRepository extends PgSqlRepository {

    @Inject
    public ItemRepository(Pool pool, PgDbExceptionMapper exceptionMapper) {
        super(pool, exceptionMapper);
    }

    public Future<Optional<Item>> findById(UUID id) {
        return this.<Item>query("SELECT id, name, description FROM items WHERE id = $1")
                .params(Tuple.of(id))
                .mapping(Item::fromRow)
                .one();
    }
}
```

### Filtering repository reads

Use `dev.vertique.db.query.Condition` with `query`, `pagedQuery` or `offsetPagedQuery`.
Each `where` call adds one or more predicates with AND. Choose the column in application
code. Dot-separated names are validated and quoted segment by segment, preserving case.
Values are bound separately, including a null passed to `eq`.

```java
return this.<Order>query("SELECT * FROM orders")
        .where(Condition.eq("customer_id", customerId))
        .mapping(this::mapOrder)
        .list();
```

For optional filters, use the `IfPresent` methods. Each validates its column even
when its value is absent. Required `eq` and `lt` bind null. Use `isNull` to test for null.
A null collection omits `inIfPresent`. An empty collection passed to `in` or
`inIfPresent` matches no rows. Collections and arrays are copied. Other driver
values must stay stable until execution.

```java
import static dev.vertique.db.query.Condition.*;

// Inside a repository method
return this.<Order>pagedQuery("SELECT * FROM orders")
        .where(inIfPresent("scope_key", scopes),
               or(eqIfPresent("owner", owner), eqIfPresent("delegate", delegate)),
               gteIfPresent("created_at", from), ltIfPresent("created_at", until))
        .mapping(this::mapOrder)
        .orderBy("id").uniqueKey("id").page();
```

`and`, `or` and `where` require at least one non-null child and reject null elements.
Use `omit()` to skip a domain-specific optional filter. An all-omitted group disappears,
including an OR. For an explicit denial supply a predicate that matches no rows.

An existing WHERE is grouped before adding filters, so an OR cannot bypass them.
Base parameters come first, followed by conditions in call order and then non-null
cursor values. Reusing the builder starts from its current SQL and parameters each time.
Offset data and count use the same filtered statement and values.

The builder composes the SELECT at build time, before any client call. Batch execution
cannot use `where`. An adapter without condition support throws `UnsupportedOperationException`
on opt-in. Calls without `where` retain their existing behavior.

#### Custom predicates

Use `Condition.sql` for one **trusted, application-owned** predicate. Never pass request
text as SQL. Choose columns from your own allowed set. `identifier` validates and quotes
a path, it does not decide which columns a caller may use.

```java
Condition visible = Condition.or(Condition.eq("owner_id", userId),
                                 Condition.eq("delegate_id", userId));
Condition filter = Condition.sql("{0} AND {1} ->> {2} = {3}",
        visible, Condition.identifier("t.metadata"), "priority", priority);
```

An identifier inserts a quoted path and a condition inserts a grouped expression.
All other values bind in occurrence order. Repeating `{0}` twice binds twice.
Use `(Object) array` or `(Object) null` for one varargs slot.

Use zero-based decimal indices without leading zeroes, and reference every argument.
Slots inside parentheses are active. Slots inside PostgreSQL quoted strings, escape
strings, dollar quotes, quoted identifiers and comments are literal text.
The factory rejects invalid slots, unused arguments, omitted nested predicates,
raw positional parameters, separators and unbalanced delimiters with
`InvalidDataAccessUsageException`. The database checks expression grammar and types.

Composition errors, their causes, composition logs and the diagnostic strings of
conditions and identifier tokens exclude supplied SQL, paths and values.
Execution failures retain the usual database exception translation, which can include
statement text. Keep values in parameters.

### `Query<T>`

Fluent builder and executor for non-paginated statements. Configuration methods return the builder;
terminal methods build and execute in one step.

| Builder method | Effect |
|---|---|
| `.sql(String)` | The statement |
| `.on(SqlClient)` | Run on a specific connection instead of the pool — required inside a transaction |
| `.params(Tuple)` | Prepared-statement parameters |
| `.mapping(RowMapper<T>)` | Row mapper; required by `one`, `list`, `returning`, `returningOptional`, `stream` |
| `.queryClause(QueryClause)` | Append a vendor clause after the SQL |
| `.batch(List<Tuple>)` | Batch parameters for `execute()` |

| Terminal method | Returns | Notes |
|---|---|---|
| `.one()` | `Future<Optional<T>>` | **At most one row.** Zero rows is empty; two or more fail with `IncorrectResultSizeDataAccessException` |
| `.list()` | `Future<List<T>>` | All rows; empty list when none match |
| `.execute()` | `Future<Integer>` | Affected rows; for a batch, the total across all entries |
| `.returning()` | `Future<T>` | **Exactly one row.** Zero fails with `DataAccessException`, two or more with `IncorrectResultSizeDataAccessException` |
| `.returningOptional()` | `Future<Optional<T>>` | **At most one row.** Zero rows is a valid outcome; two or more fail with `IncorrectResultSizeDataAccessException` |
| `.count()` | `Future<Long>` | Single-column result; `0L` when no rows; a multi-column row fails with `InvalidDataAccessUsageException` |
| `.rows()` | `Future<RowSet<Row>>` | Unmapped escape hatch, still exception-translated |
| `.stream(int fetchSize)` | `Future<ReadStream<T>>` | Server-side cursor; requires a `SqlConnection` |

`.one()`, `.list()`, `.returning()`, `.returningOptional()`, and `.stream(...)` throw
`IllegalStateException` **synchronously** when no `.mapping(...)` was configured — that is a wiring
error, not a runtime failure, so it does not travel as a failed future.

```java
// Mutation with RETURNING — exactly one row expected
this.<Item>query("INSERT INTO items (id, name) VALUES ($1, $2) RETURNING *")
        .params(Tuple.of(id, name))
        .mapping(Item::fromRow)
        .returning();

// INSERT ... ON CONFLICT DO NOTHING — zero rows is fine
this.<Item>query("INSERT INTO items (id, name) VALUES ($1, $2) ON CONFLICT DO NOTHING RETURNING *")
        .params(Tuple.of(id, name))
        .mapping(Item::fromRow)
        .returningOptional();

// Batch insert
var tuples = items.stream().map(i -> Tuple.of(i.id(), i.name())).toList();
this.<Void>query("INSERT INTO items (id, name) VALUES ($1, $2)")
        .batch(tuples)
        .execute();

// Locked read inside a transaction
transaction().execute(conn ->
        this.<Item>query("SELECT id, name FROM items WHERE id = $1")
                .on(conn)
                .params(Tuple.of(id))
                .mapping(Item::fromRow)
                .queryClause(PgLockMode.FOR_UPDATE)
                .one());
```

`.batch(...)` and `.queryClause(...)` are mutually exclusive — combining them fails with
`InvalidDataAccessUsageException`.

**Streaming.** `.stream(fetchSize)` builds a Vert.x row stream over a prepared statement and needs a
real connection, so `.on(conn)` inside `transaction().execute(...)` or `withConnection(...)` is
mandatory; a pool client fails with `InvalidDataAccessUsageException`. The statement is closed when
the stream ends or errors, so set both a `handler` and an `endHandler` (or call `close()`).

```java
repository.transaction().execute(conn ->
        repository.<Item>query("SELECT id, name FROM items")
                .on(conn)
                .mapping(Item::fromRow)
                .stream(100)
                .compose(stream -> {
                    Promise<Void> done = Promise.promise();
                    stream.handler(this::process)
                          .endHandler(done::complete)
                          .exceptionHandler(done::fail);
                    return done.future();
                }));
```

### `PagedQuery<T>`

Keyset pagination using fetch-N+1: the builder requests `pageSize + 1` rows to decide whether a next
page exists, without a `COUNT(*)`.

| Builder method | Effect |
|---|---|
| `.sql(String)` | Base SQL — no `ORDER BY`, `LIMIT`, or `OFFSET` |
| `.on(SqlClient)` | Run on a specific connection |
| `.params(Tuple)` | Base WHERE parameters; keyset parameters are appended automatically |
| `.mapping(RowMapper<T>)` | Required |
| `.orderBy(String...)` | Columns in sort priority order — all `ASC`, nulls `DISALLOW` |
| `.orderBy(OrderDirection, String...)` | Uniform direction, nulls `DISALLOW` |
| `.orderBy(OrderDirection, NullHandling, String...)` | Uniform direction and null policy |
| `.orderBy(OrderKey, OrderKey...)` | Per-column direction and null policy |
| `.uniqueKey(String...)` | Declares which order columns form a unique key |
| `.pageSize(int)` | Page size for `page()`, the first page (default `20`); a cursor passed to `page(PageCursor)` always carries its own size, which is the one used |
| `.queryClause(QueryClause)` | Vendor clause appended after `LIMIT` |

| Terminal method | Returns |
|---|---|
| `.page()` | `Future<PagedResult<T>>` — first page at the default size |
| `.page(PageCursor)` | `Future<PagedResult<T>>` — the page the cursor addresses |
| `.page(PageRequest)` | `Future<Page<T>>` — the page a backend-neutral `dev.vertique.core.pagination.PageRequest` asks for; the value is the same `PagedResult` |

```java
Future<PagedResult<Item>> first = this.<Item>pagedQuery(
                "SELECT id, name, created_at FROM items WHERE status = $1")
        .params(Tuple.of("active"))
        .mapping(Item::fromRow)
        .orderBy("created_at", "id")
        .uniqueKey("id")
        .pageSize(20)
        .page();

PageCursor next = PageCursor.fromToken(first.result().nextCursorToken());
Future<PagedResult<Item>> second = this.<Item>pagedQuery(
                "SELECT id, name, created_at FROM items WHERE status = $1")
        .params(Tuple.of("active"))
        .mapping(Item::fromRow)
        .orderBy("created_at", "id")
        .uniqueKey("id")
        .page(next);
```

**`page(PageRequest)` treats the request as client input.** It converts the request with
`PageCursor.from(...)`, so the request's limit replaces the page size in the token. A malformed
token, a token without keyset values, a token whose value count or null values do not fit the order
keys, and a limit of `Integer.MAX_VALUE` each fail the future with a `ValidationException` that does
not contain the token, before any statement is sent. `page(PageCursor)` keeps its
`IllegalArgumentException` failures. A well-formed token with a value of the wrong type for its
column is not detected here and fails when the statement runs.

**`orderBy` rejects bad input when it is called**, the same way on keyset and offset queries: a null argument or column name fails with `NullPointerException`, an empty column list or a duplicate column with `IllegalArgumentException`, and, on the `String...` overloads, a blank or unsafe column name with `InvalidDataAccessUsageException` (an `OrderKey` rejects its own column when it is built).

**At least one order key is required** — building without `orderBy(...)` throws
`NullPointerException`, and `orderBy(...)` with no columns throws `IllegalArgumentException`. The
framework emits row-value comparison syntax such as
`(created_at, id) > ($2, $3)`, so every order column must appear in the `SELECT` list and be
readable by name from the returned `Row`.

**Declare a unique tiebreaker.** When the leading order column is not unique, append a unique column
(typically `id`) and name it with `.uniqueKey(...)`. Without `.uniqueKey(...)` the query logs a
WARN, once per process, that pagination may skip or duplicate rows. A `uniqueKey` column that is not among the
`orderBy` columns fails construction with `IllegalArgumentException`.

**Backward navigation** uses `PagedResult.previousCursorToken()`: each order key's direction is
reversed for the fetch and the results are reversed back in memory, so display order is preserved.

**Null keyset values** are rejected unless the corresponding `OrderKey` allows them. A cursor
carrying a null for a `DISALLOW` column fails the future with `IllegalArgumentException`; a *result
row* with a null in such a column fails the future with a `DataAccessException` whose cause is an
`IllegalStateException`. Use `.nullsFirst()` or
`.nullsLast()` on the `OrderKey` when nulls are expected.

**Cardinality** is checked at execution: a cursor whose keyset value count differs from the order-key
count fails the future with `IllegalArgumentException`.

### `PageCursor`

Stateless, opaque cursor encoding keyset values, page size, and direction. Sort direction itself is
owned by the `PagedQuery`, not by the cursor.

| Method | Purpose |
|---|---|
| `PageCursor.first(int pageSize)` | First-page cursor; `pageSize` must be positive |
| `PageCursor.of(List<Object>, int, boolean)` | Explicit construction |
| `PageCursor.of(List<Object>, int, boolean, CursorCodecs)` | …with an explicit codec set |
| `PageCursor.fromToken(String)` | Decode a token |
| `PageCursor.fromToken(String, CursorCodecs)` | …with an explicit codec set |
| `PageCursor.from(PageRequest)` | First-page cursor, or the decoded token with the request's limit and the token's direction, using the global codec set; rejects bad input with `ValidationException` |
| `toToken()` / `toToken(CursorCodecs)` | Encode to a Base64URL token |
| `isFirstPage()`, `keysetValues()`, `pageSize()`, `backward()` | Accessors |
| `withPageSize(int)` | Copy with a different page size |
| `withPageSize(int, int min, int max)` | …validating the range first |
| `validatePageSize(int min, int max)` | Range check only |

`withPageSize(int, int, int)` and `validatePageSize(int, int)` throw
`PageSizeConstraintViolationException` when the requested size falls outside `[min, max]`. That
exception extends `DbValidationException` → `ValidationException`, so an unclamped client page size
surfaces as HTTP 400 rather than a 500. Nothing clamps silently — call one of these explicitly at
the API boundary if you accept a client-supplied page size.

`fromToken` throws `IllegalArgumentException` for a null, empty, malformed, or unknown-prefix token.

**Keyset value types** are preserved across encode/decode by a type prefix:

| Type | Prefix | Type | Prefix |
|---|---|---|---|
| `null` | `null:` | `String` | `str:` |
| `java.util.UUID` | `uuid:` | `Integer` | `int:` |
| `java.time.Instant` | `instant:` | `Long` | `long:` |
| `java.time.OffsetDateTime` | `odt:` | `Short` | `short:` |
| `java.time.LocalDateTime` | `ldt:` | `Double` | `double:` |
| `java.time.LocalDate` | `date:` | `Float` | `float:` |
| `java.math.BigDecimal` | `bigdec:` | `Boolean` | `bool:` |

Anything else needs a `CursorValueCodec` — see [Extension Points](#extension-points).

### `PagedResult<T>`

```java
public record PagedResult<T>(List<T> items, String nextCursorToken, String previousCursorToken)
        implements Page<T>
```

`Page` is `dev.vertique.core.pagination.Page`, so a `PagedResult` can be returned wherever a
backend-neutral page is expected.

| Member | Type | Meaning |
|---|---|---|
| `items()` | `List<T>` | Current page; never null, may be empty |
| `nextCursorToken()` | `String` | Forward token, or `null` on the last page |
| `previousCursorToken()` | `String` | Backward token, or `null` on the first page |
| `hasMore()` | `boolean` | `nextCursorToken != null` |
| `hasPrevious()` | `boolean` | `previousCursorToken != null` |
| `size()` | `int` | Item count on this page |
| `PagedResult.empty()` | static | Empty page with both tokens `null` |

Annotated `@JsonInclude(NON_NULL)`, so null tokens are omitted from JSON.

### `OffsetPagedQuery<T>`

Offset pagination. Runs the `COUNT(*)` and the data query in parallel via `Future.all(...)` and
returns both the page and the total.

Builder methods match `PagedQuery` except that there is no `uniqueKey(...)` and `queryClause` is
appended after `OFFSET`. Terminals are `.page(int page)` (default page size) and
`.page(int page, int pageSize)`. A negative page or a page size below 1 fails the future with
`IllegalArgumentException`.

```java
offsetPagedQuery("SELECT id, name, created_at FROM items WHERE status = $1")
        .params(Tuple.of("active"))
        .mapping(Item::fromRow)
        .orderBy("created_at", "id")
        .pageSize(20)
        .page(0);

offsetPagedQuery("SELECT id, name FROM items")
        .mapping(Item::fromRow)
        .orderBy(OrderKey.desc("created_at"), OrderKey.asc("id"))
        .page(2, 15);
```

A service using `dev.vertique.core.pagination` can pass `new OffsetRequest(2, 15)` to
`.page(request)` on the builder or query. This returns `Future<OffsetResult<T>>` with the same
database result object and runs the same data and count statements as `.page(2, 15)`.

### `OffsetPagedResult<T>`

```java
public record OffsetPagedResult<T>(List<T> items, long totalItems, int page, int pageSize)
        implements OffsetResult<T>
```

| Member | Type | Meaning |
|---|---|---|
| `items()` | `List<T>` | Defensive copy; never null |
| `totalItems()` | `long` | Total matching rows |
| `page()` / `pageSize()` | `int` | Zero-based page number and page size |
| `totalPages()` | `int` | `ceil(totalItems / pageSize)`; 0 when empty, clamped to `Integer.MAX_VALUE` |
| `first()` / `last()` | `boolean` | `page == 0` / `page >= totalPages - 1` |
| `size()` / `isEmpty()` | `int` / `boolean` | Item count on this page |
| `OffsetPagedResult.empty(int page, int pageSize)` | static | Empty page |

The compact constructor rejects a negative `totalItems` or `page` and a `pageSize` below 1 with
`IllegalArgumentException`. Annotated `@JsonInclude(NON_NULL)`.

### Ordering types

`OrderKey` is `(String column, OrderDirection direction, NullHandling nullHandling)`. Construct with
`OrderKey.asc(col)`, `OrderKey.desc(col)`, or `OrderKey.of(col, direction)`, then refine with
`.nullsFirst()`, `.nullsLast()`, or `.disallowNulls()`. `reverse()` flips the direction. The column
name is validated through `SqlIdentifier` in the compact constructor.

| `OrderDirection` | SQL | Keyset operator |
|---|---|---|
| `ASC` | `ORDER BY col ASC` | `>` |
| `DESC` | `ORDER BY col DESC` | `<` |

| `NullHandling` | Meaning |
|---|---|
| `DISALLOW` | Nulls are a programming error in this column — the default |
| `NULLS_FIRST` | Nulls sort first |
| `NULLS_LAST` | Nulls sort last |

### Transactions

`transaction()` returns a `TransactionBuilder` that is meant to be executed once. It auto-commits on
success, auto-rolls back on failure, and translates the failure through the repository's exception
mapper. The builder holds only the isolation level, read-only flag and deadline, so a second
`execute` on the same builder runs an independent transaction with the same settings (a deadline is
measured from that call); build a fresh builder per transaction.

```java
// Database-default isolation, read-write
repository.transaction().execute(conn -> doWork(conn));

// Serializable
repository.transaction().serializable().execute(conn -> doWork(conn));

// Read-only, repeatable read
repository.transaction().repeatableRead().readOnly().execute(conn -> readWork(conn));

// Named for diagnostics — the name becomes the exception-translation context
repository.transaction().execute("items archiveBefore", conn -> archive(conn, cutoff));
```

| Method | Effect |
|---|---|
| `.isolationLevel(IsolationLevel)` | `READ_COMMITTED`, `REPEATABLE_READ`, or `SERIALIZABLE` |
| `.serializable()` / `.repeatableRead()` | Shorthands |
| `.readOnly()` | Issues `SET TRANSACTION READ ONLY` |
| `.deadline(Duration)` | Bounds the transaction; the duration must be positive (see below) |
| `.execute(fn)` | Runs with the context `"Transaction failed"` |
| `.execute(operationName, fn)` | Runs with `operationName` as the translation context |

#### Transaction deadline

`.deadline(Duration)` bounds one transaction on a monotonic clock, measured from the `execute` call
(a wait for a pooled connection counts). If the work's future has not completed by then, the
transaction fails with `TransactionDeadlineExceededException` and is rolled back.

```java
repository.transaction().deadline(Duration.ofSeconds(5)).execute(conn -> doWork(conn));
```

- **Late work writes nothing.** The lambda receives a guarded connection that refuses every statement
  executed after the deadline with `TransactionDeadlineExceededException`, so a continuation that
  resumes late cannot write in this transaction or in the pool's next holder. Bind builders with
  `.on(conn)` on that connection as usual.
- **Completed work commits.** Work whose future completed before the deadline commits, even when the
  commit itself ends after the deadline.
- **Unavailable calls.** The guarded connection always fails `prepare()`, `begin()` and `close()` with
  `InvalidDataAccessUsageException`. `Query.stream(...)` prepares its statement, so it is unavailable
  in a deadline-bounded transaction.
- **Honest bound.** A statement already running in the database at the deadline finishes or fails
  first, and the rollback queues behind it, so locks are released only when the database returns it.
  No database timeout is set and no cancel request is sent.
- **Not translated, not retried.** The exception reaches the caller unchanged, even through a custom
  `DbExceptionMapper`, and is not a `TransientDataAccessException`. There is no configuration key.
- Without `.deadline(...)` nothing changes: no timer, and the lambda receives the pooled connection.

Every statement inside the lambda must be bound to the transactional connection with `.on(conn)`;
a builder left on the pool silently runs outside the transaction.

`Savepoint.execute(conn, name, fn)` gives partial rollback inside an open transaction for work that
fails with something other than a failed SQL statement: on success the savepoint is released, on
failure it is rolled back to and the original error propagates, and the surrounding transaction stays
open. A failed SQL statement inside the savepoint, such as a unique-key violation, fails the whole
transaction even when the work recovers from it and the savepoint is rolled back: the transaction
does not commit and the future returned by `execute` fails (see
[Transaction completion](#transaction-completion)). The name must be a valid SQL identifier.

```java
repository.transaction().serializable().execute(conn ->
        doPartOne(conn)
                // doRiskyWork fails with a non-SQL failure, such as a business-rule check
                .compose(v -> Savepoint.execute(conn, "sp1", c -> doRiskyWork(c))
                        .recover(err -> Future.succeededFuture())) // writes made inside sp1 are undone
                .compose(v -> doPartTwo(conn)));
```

`TransactionOptions` is the record the builder hands to the vendor base class: `isolationLevel`
(`null` means the database default) and `readOnly`, with `TransactionOptions.DEFAULTS` for read-write
at the database default. Application code never constructs it. A custom vendor repository that
overrides `applyTransactionOptions(SqlConnection, TransactionOptions)` reads it and issues
`IsolationLevel.sql()` — `READ COMMITTED`, `REPEATABLE READ`, or `SERIALIZABLE`.

`withConnection(fn)` runs on a pooled connection with **no** transaction, translating failures the
same way. Use it for read paths and for `stream(...)`.

#### Transaction completion

`TransactionCompletion.onSettled(conn, onCommit, onFailure)` runs work strictly after a transaction
settles. Call it from inside the transaction work with the connection the work received; it works for
a transaction opened by `.execute(...)`, by `Pool.withTransaction`, or by the application.

```java
repository.transaction().execute(conn ->
    writeRows(conn).onSuccess(v -> TransactionCompletion.onSettled(
        conn,
        () -> notifyListeners(),                    // after the commit
        cause -> log.debug("not committed", cause)))); // rolled back, or the commit failed
```

- **Exactly one callback runs** once the transaction settles: `onCommit` after the commit is
  durable and visible to other sessions, `onFailure` when it did not commit. Registrations are
  independent and unordered. A rollback to a savepoint does not settle the outer transaction.
- **`onFailure` carries the raw settlement failure**: an explicit rollback reports
  `TransactionRollbackException`, a failed commit (for example a deferred constraint) reports the
  database error, and a connection lost during the commit may leave the outcome unknown. It does not
  carry the application's own failure; capture that separately.
- **Fails fast.** A handle that is not a connection (for example the pool), a connection with no
  active transaction, and a transaction that has already settled throw `IllegalStateException`;
  nothing is delivered as though committed.
- **Threading.** Callbacks run on the transaction's Vert.x context, are never offloaded, must not
  block, and run before the transaction's own result future completes. An `Exception` a callback throws
  is caught, logged at warn, and swallowed (an `Error` propagates); it does not affect the enclosing
  operation or the other registrations.
- **Not a durability mechanism.** If the process stops after the commit, the callback never runs.
  Use an outbox for work that must not be lost.
- **A failed statement fails the whole transaction.** The PostgreSQL client aborts the transaction
  on any failed SQL statement, even when the work recovers from it and rolls back to a savepoint:
  the commit never happens, `onFailure` runs, and the transaction's own result fails. The callback
  runs after the settlement, so work it needs from the database belongs on its own connection.

### `RowMapper<T>` and `Rows`

```java
@FunctionalInterface
public interface RowMapper<T> {
    T map(Row row);
}
```

`Rows` holds null-safe column extractors; each returns `null` or `Optional.empty()` for SQL NULL.

| Method | Returns |
|---|---|
| `enumValue(row, column, enumType)` | `E` |
| `optionalEnum(row, column, enumType)` | `Optional<E>` |
| `uuidOrNull(row, column)` | `UUID` |
| `optionalUuid(row, column)` | `Optional<UUID>` |
| `offsetDateTimeOrNull(row, column)` | `OffsetDateTime` |
| `instantOrNull(row, column)` | `Instant` |
| `localDateOrNull(row, column)` | `LocalDate` |
| `integerOrNull(row, column)` | `Integer` |
| `longOrNull(row, column)` | `Long` |
| `booleanOrNull(row, column)` | `Boolean` |
| `jsonObjectOrNull(row, column)` | `JsonObject` |
| `optionalJson(row, column)` | `Optional<JsonObject>` |
| `jsonOrNull(row, column, type)` | `T` — `JsonObject` mapped to `type` |

### `SqlIdentifier`

The only sanctioned way to put a caller-supplied name into SQL.

```java
// validate() — fail fast at entry points. Letters, digits, underscores; first character a letter
// or underscore; up to three dot-separated segments. Returns the input for fluent chaining.
SqlIdentifier.validate("created_at");        // ok
SqlIdentifier.validate("id; DROP TABLE--");  // throws InvalidDataAccessUsageException

// quote() — defence in depth at composition sites; doubles embedded quotes.
SqlIdentifier.quote("name");    // "name"
SqlIdentifier.quote("t.name");  // "t"."name"
SqlIdentifier.quote("a\"b");    // "a""b"

// validateColumnNames() — bulk check used by both pagination builders.
SqlIdentifier.validateColumnNames("created_at", "id");
```

`OrderKey` validates at construction; `PagedQuery` and `OffsetPagedQuery` validate their `orderBy`
columns; vendor builders quote every column during composition.

### `DbPoolConfig`

The typed `db` config section — see [Configuration](#configuration) for every key.
`DbPoolConfig.validate()` returns a list of warning strings for likely misconfigurations — an unset
host, a non-positive `maxPoolSize`, a trust store configured while `sslMode` is `DISABLE`. It never
throws. `DbModule` calls it when it creates the `DbPoolConfig` binding and logs each warning at
WARN (see [`DbModule`](#dbmodule)); a warning never fails startup.

### `DbSchemas`

Immutable placement metadata: a schema name per placement name.

```java
public record DbSchemas(Map<String, String> mappings) {
    public static DbSchemas empty();
    public Optional<String> schema(String instanceName);
}
```

The constructor copies the map defensively; `mappings()` is immutable. It throws
`NullPointerException` for a null map, key or value and `ConfigurationException` for a blank key or
value. `schema(name)` is empty for a name with no mapping. The class holds no SQL rendering, JDBC,
Flyway or PostgreSQL types.

An application injects `DbSchemas` to place its own tables under the same names the migrations use:

```java
@Inject
public OrderRepository(Pool pool, PgDbExceptionMapper mapper, DbSchemas schemas) {
    super(pool, mapper);
    this.orders = PgTableNames.qualify(schemas, "app", "orders");   // "app_data"."orders" when mapped
}
```

`PgTableNames` lives in `dev.vertique:vertique-db-postgresql`. Code that constructs a framework
adapter directly passes the same `DbSchemas` to the adapter constructor that accepts one.

### `DbSchemasModule`

Declares `DbSchemas` as an optional binding (`@BindsOptionalOf`). Adapter modules and
`dev.vertique:vertique-db-flyway` include it and consume `Optional<DbSchemas>`, so a component that
includes no module providing placement — one with only a `Pool` and an exception mapper, for example —
keeps compiling and runs with unqualified SQL. Application components rarely include it directly.

### `MigrationDefinition`

```java
public record MigrationDefinition(String name, List<String> locations, List<String> dependsOn) {}
```

Immutable declaration of one named migration instance: its name, the scheme-qualified locations of its
scripts (for example `classpath:db/migration/job`) and the names of instances that must migrate first.
The constructor rejects nulls and copies both lists; it validates neither the name nor the locations.
The migration engine that consumes a definition interprets `locations` and enforces the name rules —
`dev.vertique:vertique-db-flyway` is the only engine today, and its rules are documented there.

Definitions carry no runtime services. A module or application contributes one with
`@Provides @IntoSet MigrationDefinition`. A definition's name is also the key under which
`db.schemas` places that instance's tables.

### Migration contract

```java
public interface MigrationRunner {
    Future<MigrationResult> migrate(Vertx vertx);
}

public record MigrationResult(int migrationsApplied, String targetVersion) {}
```

`targetVersion` is `null` when nothing was applied. Implementations wrap vendor failures in
`MigrationException` (extends `dev.vertique.core.exception.VertiqueException`). A runner may attach a
partial `MigrationResult`, readable through `partialResult()`, and `partialResult()` is `null`
otherwise. The Flyway runner attaches none: a failed single-history run carries no progress, and a
failed named run reports its progress through `MigrationRunException.report()`, which is `null` when
the failure came before any report existed.

Run migrations before deploying verticles:

```java
migrationRunner.migrate(vertx)
        .compose(result -> vertx.deployVerticle(httpVerticle));
```

### `DbModule`

Provides `DbPoolConfig` as a `@Singleton`, parsed from the `db` config section. Each warning from
`DbPoolConfig.validate()` — missing host, non-positive pool size, a trust store under `sslMode`
`DISABLE` — is logged at WARN when the binding is created; a warning never fails startup. Include it
alongside a vendor module.

It also provides `DbSchemas`, the `schemas` of that same `DbPoolConfig` (see
[Schema placement](#schema-placement-dbschemas)). The binding is created when first requested and
opens no connection. Because `db.schemas` is part of the `db` section, a malformed `db.schemas` fails
the `DbPoolConfig` binding, and with it the pool and every adapter that needs it, not component
creation.

An application that supplies its own `DbSchemas` binding must not include `DbModule`: Dagger reports
the duplicate binding at compile time and there is no silent precedence. Such a component also
provides `DbPoolConfig` itself.

```java
@Singleton
@Component(modules = {
    VertxModule.class,
    ConfigModule.class,
    RestModule.class,
    DbModule.class,
    DbPostgresqlModule.class,
    DbFlywayModule.class,
    AppModule.class,
    ResourceModule.class
})
interface AppComponent {
    HttpVerticle httpVerticle();
    MigrationRunner migrationRunner();
}
```

---

## Exceptions

### Hierarchy

`DataAccessException` extends `dev.vertique.core.exception.TechnicalException`, so an untranslated
database failure reaching the REST layer renders as HTTP 500.

```
TechnicalException (core.exception)
└── DataAccessException
    ├── TransientDataAccessException            — may succeed on retry
    │   ├── ConnectionException                 — database unreachable or connection lost: network failure, SQL state class 08 and 57P01–57P04
    │   ├── QueryTimeoutException               — statement exceeded its time limit, or the wait for a pooled connection timed out
    │   └── DeadlockException                   — deadlock detected
    ├── TransactionDeadlineExceededException    — transaction deadline passed; non-transient
    ├── DataIntegrityViolationException         — constraint violation
    │   ├── UniqueConstraintViolationException  — unique / primary key
    │   └── ForeignKeyViolationException        — foreign key
    ├── ConcurrencyFailureException
    │   ├── OptimisticLockingFailureException   — serialization failure
    │   └── PessimisticLockingFailureException  — lock not available
    └── InvalidDataAccessUsageException         — programming errors: bad SQL, bad permissions
        └── IncorrectResultSizeDataAccessException — expectedSize() / actualSize()
```

```
ValidationException (core.exception)
└── DbValidationException
    └── PageSizeConstraintViolationException    — requestedPageSize(), minPageSize(), maxPageSize()
```

Every `DataAccessException` carries three nullable context fields populated by vendor translators:

| Accessor | Example |
|---|---|
| `sqlState()` | `"23505"` |
| `constraintName()` | `"uk_users_email"` |
| `tableName()` | `"users"` |

**Translate at the API boundary.** This module deliberately installs no bridge into the REST or
services pipelines: a `DataIntegrityViolationException` that escapes a repository becomes a 500.
Catch it where the operation has business meaning and rethrow a core semantic type — usually
`ConflictException` for a unique violation, which the REST pipeline renders as 409.

`TransientDataAccessException` is the retry-safe root:

```java
@Retry(retryOn = {TransientDataAccessException.class})
Future<Item> findById(UUID id);
```

### `DbExceptionMapper`

The hierarchy-aware translator every repository holds. It extends
`dev.vertique.core.failure.FailureMapper`, inheriting the superclass walk, the lookup cache, and both
`on(...)` overloads with covariant return types for chaining.

```java
var mapper = new DbExceptionMapper();

// A typed DataAccessException subtype
mapper.on(DatabaseException.class, (e, ctx) -> new DataAccessException(ctx, e));

// Or an application business exception — translate() returns Throwable, not DataAccessException
mapper.on(EmailAlreadyUsedException.class, (e, ctx) -> new EmailAlreadyInUseException(e.getEmail()));

Throwable translated = mapper.translate(rawException, "Failed to save user");
Throwable fallbackContext = mapper.translate(rawException); // context defaults to getMessage()
```

Two behaviours come from the base class and are inherited by every vendor mapper:

- The **constructor registers a `DataAccessException` pass-through**, so an already-typed exception
  travels unchanged through any number of translation layers.
- The **`fallback` override wraps every unmapped throwable in `DataAccessException`**. This is an
  override, not a registered translator, so it cannot be selectively removed.

`dev.vertique:vertique-db-postgresql` extends this class as `PgDbExceptionMapper`, adding SQL-state
translations on top; it does not re-register the pass-through and does not override `fallback`. A
subclass of your own must not either — re-registering the pass-through would shadow the base entry,
and overriding `fallback` would change the catch-all contract for every repository using the mapper.

Because `translate(...)` returns `Throwable`, a caller cannot assume a `DataAccessException` came
back. The `recover(...)` pattern in repositories works regardless of which type a translator
produced.

---

## Configuration

`DbModule` parses the `db` section into `DbPoolConfig`.

```json
{
  "db": {
    "host": "localhost",
    "port": 5432,
    "database": "mydb",
    "user": "app",
    "password": "secret",
    "maxPoolSize": 10,
    "sslMode": "VERIFY_FULL",
    "trustStorePath": "/etc/certs/db-ca.pem"
  }
}
```

| Key | Type | Default | Meaning |
|---|---|---|---|
| `host` | string | — | Database host |
| `port` | int | — | Database port; the vendor module applies its own default |
| `database` | string | — | Database name |
| `user` | string | — | Database user |
| `password` | string | — | Database password |
| `maxPoolSize` | int | `5` | Maximum pooled connections |
| `maxWaitQueueSize` | int | `-1` | Requests allowed to wait for a connection; `-1` is unbounded |
| `eventLoopSize` | int | `0` | Event-loop threads for the pool; `0` uses the Vert.x default |
| `connectionTimeoutMs` | int | `30000` | Maximum wait for a pooled connection; the wait that times out surfaces as `QueryTimeoutException` |
| `connectTimeoutMs` | int | `60000` | Maximum time to establish the TCP connection to the database; the timeout surfaces as `ConnectionException` |
| `idleTimeoutMs` | int | `0` | Idle time before eviction; `0` disables |
| `maxLifetimeMs` | int | `0` | Maximum connection lifetime; `0` is unlimited |
| `poolCleanerPeriodMs` | int | `1000` | Pool cleaner interval |
| `cachePreparedStatements` | boolean | `false` | Cache prepared statements per connection |
| `preparedStatementCacheMaxSize` | int | `256` | Prepared-statement cache size per connection |
| `reconnectAttempts` | int | `0` | Reconnect attempts; `0` disables |
| `reconnectIntervalMs` | long | `1000` | Delay between reconnect attempts |
| `properties` | map | `{}` | Vendor-specific connection properties |
| `schemas` | object | `{}` | Schema per placement name; see [Schema placement](#schema-placement-dbschemas) |
| `sslMode` | string | `"DISABLE"` | Vendor SSL mode; PostgreSQL accepts `DISABLE`, `ALLOW`, `PREFER`, `REQUIRE`, `VERIFY_CA`, `VERIFY_FULL` |
| `trustAll` | boolean | `false` | Skip certificate verification — development only |
| `trustStorePath` | string | — | Trust store file (PEM, JKS, PKCS12); type inferred from the extension |
| `trustStorePassword` | string | — | Required for JKS and PKCS12, ignored for PEM |
| `trustStoreType` | string | — | Explicit `PEM`, `JKS`, or `PKCS12` |
| `keyPath` | string | — | Client private key (PEM) for mutual TLS |
| `certPath` | string | — | Client certificate (PEM) for mutual TLS |

Unknown keys are ignored. `keyPath` and `certPath` are a pair — mutual TLS needs both.

`password` and `trustStorePassword` are read from configuration and stay readable through their
accessors. The config mapper behind `ConfigParser` serializes each as `"***"` when set and omits it
when absent, because the names match the shared secret rule (`ConfigSecretRenderer` in
`dev.vertique:vertique-core`); `ConfigParser` rejects a literal `"***"` as their value, so a masked
dump cannot be fed back as the password. `properties` carries `@ConfigSecret`: the bag may carry a secret
under any key, so the config mapper serializes it whole as `"***"` when non-empty (`{}` when empty). `toString()` renders all three as `<redacted>`.
Only the config mapper masks — serializing the record with another `ObjectMapper` prints the
passwords.

### Schema placement (`db.schemas`)

The optional `db.schemas` object is bound into `DbPoolConfig.schemas()` as a `DbSchemas`, and
`DbModule` exposes it as a separate binding.

```json
{
  "db": {
    "schemas": {
      "job": "jobs",
      "app": "app_data"
    }
  }
}
```

- **Keys are open.** Any name works: an adapter's instance name (`job`, `workflow`, `inbox-outbox`)
  or an application name such as `app`. A key needs no migration declaration, and a key that matches
  no instance is valid.
- **Values are non-blank strings**, kept verbatim. No vendor identifier rule, quoting or length limit
  applies here; the consumer validates at its own engine boundary (for PostgreSQL,
  `PgTableNames.qualify` when an adapter is constructed).
- **Absent means unqualified.** No `db` section, an absent or JSON-null `schemas`, `{}` or an absent
  key yield no entry, and SQL for that name stays unqualified.
- **Malformed input fails the `db` section with a `ConfigurationException`** that never echoes a
  value: a blank key names `db.schemas`; a null, non-string or blank value names `db.schemas.<key>`.
  A `db` or `schemas` that is not an object fails with the parser's generic message for the `db`
  section.

**Check the keys yourself.** Open keys cannot be validated, so a misspelled key (`workflows` for
`workflow`) leaves the intended placement unmapped and its SQL unqualified, with no error. Compare
`DbSchemas.mappings()` with your instance names before deploying.

---

## Extension Points

### Custom exception translation

Register translators on a `DbExceptionMapper` with `on(...)`. A translator is a
`dev.vertique.core.failure.ContextAwareFailureTranslator` — `(exception, context) -> Throwable` —
where `context` names the failing operation. It may return a typed `DataAccessException` subtype or
an application exception.

```java
public class MyPgExceptionMapper extends PgDbExceptionMapper {

    public MyPgExceptionMapper() {
        super();
        on(MyVendorException.class, (e, ctx) ->
                new UniqueConstraintViolationException(ctx, e, e.getSqlState(), e.getConstraint(), null));
        on(MyEmailConflictException.class, (e, ctx) ->
                new EmailAlreadyInUseException(e.getEmail()));
    }
}
```

Do not re-register the `DataAccessException` pass-through and do not override `fallback` — both come
from `DbExceptionMapper`.

### `PoolConnectHandler`

`PoolConnectHandler` runs once per newly established physical connection, before the connection is
admitted to the pool. It returns a `Future<Void>`, and **the framework closes the connection (the
admission signal) when that future completes** — the handler must not call `conn.close()` itself.

```java
@Provides
static PoolConnectHandler connectHandler() {
    return conn -> conn.query("SET TIME ZONE 'UTC'").execute()
            .compose(v -> conn.query("SET application_name = 'my-service'").execute())
            .mapEmpty();
}
```

The handler must complete its future. The pool applies no time limit to it:

- **A completed future admits the connection**, whether it succeeded or failed. A failed handler
  does not reject the connection and does not fail the connect attempt, so a handler that must
  guarantee its session settings has to make that failure visible itself (for example by failing
  the application's startup check).
- **A future that never completes keeps the connection out of the pool.** The connection holds one
  of the pool's `maxPoolSize` slots, callers waiting for a connection fail with
  `QueryTimeoutException` after `connectionTimeoutMs`, and the pool serves callers again only once
  the future finally completes. Give a handler that talks to the database or to another service
  its own timeout, for example `future.timeout(...)`, instead of relying on the pool; a timeout fails the
  future, so the connection is then admitted as described above.

### `MigrationRunner`

Implement it to replace the Flyway default:

```java
@Provides @Singleton
static MigrationRunner migrationRunner(LiquibaseMigrationRunner runner) {
    return runner;
}
```

### `CursorValueCodec`

Teach `PageCursor` a keyset type outside the built-in table.

```java
public interface CursorValueCodec<T> {
    String typePrefix();
    Class<T> type();
    String serialize(T value);
    T deserialize(String raw);

    static <T> CursorValueCodec<T> of(
            String prefix, Class<T> type, Function<T, String> serializer, Function<String, T> deserializer) { ... }
}
```

```java
// Global — affects every cursor built from the default codec set.
PageCursor.registerCodec(CursorValueCodec.of(
        "tenant", TenantId.class, TenantId::toString, TenantId::parse));

// Or scoped, without touching global state.
CursorCodecs codecs = CursorCodecs.defaults()
        .with(CursorValueCodec.of("tenant", TenantId.class, TenantId::toString, TenantId::parse));
PageCursor cursor = PageCursor.fromToken(token, codecs);
```

`registerCodec` is synchronized and additive; registering a prefix or type that is already known
throws `IllegalArgumentException`. `CursorCodecs.with(...)` returns a new instance and leaves the
receiver untouched, so prefer it when a codec should not become process-global.

### `QueryClause`

```java
public interface QueryClause {
    String sql(); // e.g. "FOR UPDATE SKIP LOCKED"
}
```

Implement it — typically as an enum, like the vendor's `PgLockMode` — to append a trailing SQL
fragment to a query. **`sql()` is interpolated verbatim with no escaping**, so it must return a
compile-time constant or a developer-controlled string, never anything derived from user input.

---

## Failures, Constraints, and Common Mistakes

| Symptom | Cause |
|---|---|
| `NullPointerException: orderKeys must not be null (call orderBy() on the builder)` | `PagedQuery` built without `orderBy(...)` |
| `IllegalArgumentException: At least one column is required` | `orderBy(...)` called with no columns |
| `IllegalArgumentException: uniqueKey column '…' does not appear in the orderBy columns` | `.uniqueKey(...)` names a column not in `orderBy` |
| WARN "no declared unique tiebreaker column" (once per process) | `PagedQuery` executed without `.uniqueKey(...)`; pagination may skip or duplicate rows |
| `IllegalArgumentException: Cursor keyset values count (…) does not match order keys count (…)` | Cursor reused against a query whose `orderBy` changed |
| `DataAccessException` caused by `IllegalStateException: Null value in column '…' … null handling is DISALLOW` | A result row has a null order-key value; use `.nullsFirst()` / `.nullsLast()` |
| `IllegalArgumentException: Invalid cursor token` | Malformed, truncated, or foreign token from the client |
| `IllegalArgumentException: Unsupported keyset value type prefix: …` | Cursor produced with a codec set the decoder does not have |
| `PageSizeConstraintViolationException` (→ HTTP 400) | Client page size outside `[min, max]` at a `validatePageSize` / `withPageSize` call |
| `InvalidDataAccessUsageException: stream() requires a SqlConnection` | `.stream(...)` on a pool client instead of `.on(conn)` |
| `InvalidDataAccessUsageException: queryClause cannot be combined with batch execution` | `.batch(...)` and `.queryClause(...)` on the same query |
| `InvalidDataAccessUsageException: count() expects a single-column result` | `.count()` on a multi-column `SELECT` |
| `IncorrectResultSizeDataAccessException` from `.one()` / `.returning()` / `.returningOptional()` | The statement matched more than one row; use `.list()` or narrow the `WHERE` |
| `IllegalStateException: A mapper must be configured via .mapping() …` | A row-mapping terminal called without `.mapping(...)` |
| `TransactionDeadlineExceededException` | The work did not finish by `.deadline(...)`, or a statement ran on its connection after the deadline; the transaction was rolled back |
| `InvalidDataAccessUsageException` from `prepare()`, `begin()`, `close()` or `.stream(...)` | Called on the connection of a deadline-bounded transaction, which refuses them |
| `IllegalArgumentException: deadline must be positive` | `.deadline(...)` given a zero or negative duration |
| Statement runs outside its transaction | A builder inside `transaction().execute(...)` missing `.on(conn)` |
| `ConnectionException` whose cause is `ConnectException`, `SocketException`, `ClosedChannelException` or `ClosedConnectionException` | The database refused, reset or dropped the connection, or `connectTimeoutMs` elapsed; check host, port and the server |
| `QueryTimeoutException` caused by `Timeout waiting for connection` | Every pooled connection is busy for longer than `connectionTimeoutMs`; raise `maxPoolSize` or shorten the statements |
| `QueryTimeoutException` caused by `Timeout waiting for connection` while no query is running | A `PoolConnectHandler` whose future never completes holds the pool's connection out of service; give the handler its own timeout |
| `ConfigurationException` naming `db.schemas` or `db.schemas.<key>` | `db.schemas` has a blank key, or a value that is null, not a string, or blank |
| Generic parse failure for the `db` section | `db` or `db.schemas` is not an object |
| Tables land in the default schema although `db.schemas` is set | The key is misspelled or does not match the instance name; `DbSchemas.mappings()` shows what was read |
| Dagger duplicate-binding error for `DbSchemas` | The application provides its own `DbSchemas` and also includes `DbModule`; pick one source |
| Application queries miss the schema the migrations used | Hand-written SQL names the table without `PgTableNames.qualify(schemas, name, table)` |
| Unique-violation surfaces as HTTP 500 | No boundary translation; catch `UniqueConstraintViolationException` and rethrow `ConflictException` |
| `IllegalArgumentException: Base SQL for paged queries must not contain ORDER BY` (or `LIMIT`, `OFFSET`) | Base SQL for a paginated query already contained that clause; the PostgreSQL implementation refuses it when the query is built, before any statement is sent |

---

## Dependencies

| Dependency | Why |
|---|---|
| `dev.vertique:vertique-core` | `@VertxConfig`, `ConfigParser`, `FailureMapper`, `ContextAwareFailureTranslator`, the core exception roots |
| `io.vertx:vertx-core` | `Vertx`, `Future`, `ReadStream` |
| `io.vertx:vertx-sql-client` | `Pool`, `SqlClient`, `SqlConnection`, `Row`, `RowSet`, `Tuple` |
| `com.google.dagger:dagger` | `DbModule` |
| `jakarta.inject:jakarta.inject-api` | `@Singleton` |
| `com.fasterxml.jackson.core:jackson-databind` | `DbPoolConfig` deserialization |
| `org.slf4j:slf4j-api` | Pagination diagnostics |
| `org.projectlombok:lombok` | Compile-time only |
