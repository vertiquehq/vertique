<!--
SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
SPDX-License-Identifier: EUPL-1.2
-->

# DB PostgreSQL Module

> **Status:** Stable
> **Package:** `dev.vertique.db.postgresql`
> **Artifact:** `vertique-db-postgresql`
> **Depends on:** `dev.vertique:vertique-db-core`, `dev.vertique:vertique-core`

PostgreSQL-specific implementation of the db-core abstractions. Provides a pre-configured failure mapper with SQL state translations, a `PgSqlRepository` base class, and the Dagger module that wires the `vertx-pg-client` connection pool.

---

## Key Classes

### `PgDbExceptionMapper`

Extends `DbExceptionMapper` with PostgreSQL-specific SQL state translations pre-registered at construction.

**Pre-configured translations:**

| Condition | Mapped to |
|-----------|-----------|
| SQL state class `08` (any `08xxx`) | `ConnectionException` |
| SQL state `23505` | `UniqueConstraintViolationException` (with constraint + table name) |
| SQL state `23503` | `ForeignKeyViolationException` (with constraint + table name) |
| SQL states `23502`, `23514` and `23P01` | `DataIntegrityViolationException` (with constraint + table name; not a unique or foreign-key subtype) |
| SQL state `40001` | `OptimisticLockingFailureException` |
| SQL state `40P01` | `DeadlockException` |
| SQL state `55P03` (lock not available) | `PessimisticLockingFailureException` |
| SQL state `57014` (statement timeout) | `QueryTimeoutException` |
| SQL states `57P01`, `57P02`, `57P03` and `57P04` (operator intervention) | `ConnectionException` |
| A state not named above that starts with `22`, `25`, `28`, `42` or `54` | `InvalidDataAccessUsageException` |
| A state that starts with `53` or `58` | `TransientDataAccessException` |
| Any other SQL state, or none | `DataAccessException` itself, with the received state (or `null`) |
| `VertxException` with a message containing `"timeout"` in any case, such as `"Timeout waiting for connection"` when the pool is exhausted | `QueryTimeoutException` |
| Network failures that are not database errors: `java.net.ConnectException` (connection refused, connect timeout), `java.net.SocketException` (connection reset), `java.nio.channels.ClosedChannelException` and `io.vertx.sqlclient.ClosedConnectionException` (connection closed) | `ConnectionException` (cause kept, no SQL state) |
| `DataAccessException` | pass-through (identity) — inherited from `DbExceptionMapper` constructor |
| Any other `Throwable` | `DataAccessException` (catch-all) — inherited from `DbExceptionMapper.fallback` |

When the exception is a `PgException`, the constraint name and table name are extracted and set on the resulting exception for precise error identification.

```java
// In a resource exception mapper:
public class UniqueConstraintExceptionMapper implements ExceptionMapper<UniqueConstraintViolationException> {
    @Override
    public Response toResponse(UniqueConstraintViolationException ex) {
        return Response.status(409)
                .entity(ProblemDetail.of(409, "Conflict",
                        "A record with that value already exists: " + ex.constraintName()))
                .build();
    }
}
```

### `PgSqlRepository`

PostgreSQL-specific repository base class. Extends `AbstractSqlRepository` and implements the `query()`, `pagedQuery()`, and `offsetPagedQuery()` factory methods returning `PgQuery.Builder`, `PgPagedQuery.Builder`, and `PgOffsetPagedQuery.Builder` respectively. Application repositories extend this class:

```java
@Singleton
public class ItemRepository extends PgSqlRepository {

    @Inject
    public ItemRepository(Pool pool, PgDbExceptionMapper exceptionMapper) {
        super(pool, exceptionMapper);
    }

    public Future<Item> create(String name, String description) {
        UUID id = UUID.randomUUID();
        return this.<Item>query(
                "INSERT INTO items (id, name, description) VALUES ($1, $2, $3)"
                        + " RETURNING id, name, description")
                .params(Tuple.of(id, name, description))
                .mapping(Item::fromRow)
                .returning();
    }

    public Future<Item> findById(UUID id) {
        return this.<Item>query("SELECT id, name, description FROM items WHERE id = $1")
                .params(Tuple.of(id))
                .mapping(Item::fromRow)
                .one()
                .map(opt -> opt.orElse(null));
    }

    public Future<List<Item>> findAll() {
        return this.<Item>query("SELECT id, name, description FROM items ORDER BY name")
                .mapping(Item::fromRow)
                .list();
    }

    public Future<PagedResult<Item>> findItems(PageCursor cursor) {
        return this.<Item>pagedQuery("SELECT id, name, description FROM items")
                .mapping(Item::fromRow)
                .orderBy("name", "id")
                .page(cursor);
    }

    public Future<OffsetPagedResult<Item>> findItemsPage(int page, int pageSize) {
        return this.<Item>offsetPagedQuery("SELECT id, name, description FROM items")
                .mapping(Item::fromRow)
                .orderBy("name", "id")
                .page(page, pageSize);
    }
}
```

`transaction().execute(...)` and `withConnection` (inherited from `AbstractSqlRepository`) automatically translate exceptions via the `PgDbExceptionMapper`.

### Filtered SELECTs

All three PostgreSQL builders support `where(Condition...)` on one SELECT,
including joins, SELECT CTEs and an optional existing WHERE. Supply each base position
from `$1` to the tuple size at least once. Repeating a base position is fine.
Only executable parameters count, including inside subqueries. PostgreSQL standard
conforming strings are assumed.

Exclude data-changing CTEs, SELECT INTO, statement separators and outer set operations,
GROUP BY, HAVING, WINDOW, ORDER BY, LIMIT, OFFSET, FETCH or lock clauses.
These restrictions protect composition. You remain responsible for supplying valid SQL.
Outer locks and paged ordering, limits or offsets throw `IllegalArgumentException`.
Other unsupported shapes and mismatched parameters throw `InvalidDataAccessUsageException`.
Use `queryClause` for row locks and the paged builders for ordering and limits.
For string membership the renderer uses `= $n` for one value and
`= ANY($n::varchar[])` for zero or many. Each consumes one position. An omitted
predicate consumes none. An all-omitted `where` still validates its base SELECT.

The driver receives numbered placeholders and a fresh tuple for each filtered build.
Opting in enables quote- and comment-aware validation before execution.

For a PostgreSQL operator use a trusted expression such as
`Condition.sql("metadata ? {0}", key)`. The question mark stays an operator.
Casts, tagged dollar strings and nested block comments are preserved. A trailing
line comment ends before any generated SQL. Use `(Object) keys` to pass a single
array to `Condition.sql("scope_key = ANY({0})", (Object) keys)`.

Composition errors, their causes, composition logs and the diagnostic strings of
conditions and identifier tokens exclude supplied SQL, paths and values.
Execution failures retain the usual database exception translation, which can include
statement text. Keep values in parameters.

### `PgQuery<T>`

PostgreSQL implementation of `Query`. In addition to the base `Query` behavior, `PgQuery` validates at construction time that the base SQL does not contain inline lock clauses (`FOR UPDATE`, `FOR SHARE`, `SKIP LOCKED`, `NOWAIT`) — these must be applied via `.queryClause(PgLockMode.xxx)` instead.

```java
// Lock mode applied via queryClause in a transaction
transaction().execute(conn ->
    this.<Item>query("SELECT id, name FROM items WHERE id = $1")
        .on(conn)
        .params(Tuple.of(id))
        .mapping(Item::fromRow)
        .queryClause(PgLockMode.FOR_UPDATE)
        .one()
);
```

Obtained automatically via `PgSqlRepository.query()` / `PgSqlRepository.query(String)` — do not construct directly.

### `PgPagedQuery<T>`

PostgreSQL implementation of `PagedQuery`. Composes paginated SQL with PostgreSQL-specific syntax: `$N` parameter placeholders, double-quoted order columns, row-value comparison for keyset conditions (uniform direction, no `NULLS FIRST`/`NULLS LAST`; mixed directions or null handling use an equivalent lexicographic predicate), and `LIMIT` clause. Validates at construction time that the base SQL does not contain `ORDER BY`, `LIMIT`, `OFFSET`, or inline lock clauses.

**Generated SQL patterns:**

```sql
-- First page (no keyset)
SELECT id, name FROM items ORDER BY "name" ASC, "id" ASC LIMIT 21

-- Subsequent page (with keyset from previous result)
SELECT id, name FROM items WHERE ("name", "id") > ($1, $2) ORDER BY "name" ASC, "id" ASC LIMIT 21

-- With base WHERE clause
SELECT id, name FROM items WHERE status = $1 AND ("name", "id") > ($2, $3)
    ORDER BY "name" ASC, "id" ASC LIMIT 21
```

Obtained automatically via `PgSqlRepository.pagedQuery()` / `PgSqlRepository.pagedQuery(String)` — do not construct directly.

### `PgOffsetPagedQuery<T>`

PostgreSQL implementation of `OffsetPagedQuery`. Composes offset-paginated SQL with PostgreSQL-specific syntax: double-quoted identifiers, `ORDER BY`, `LIMIT`, and `OFFSET` clauses. Validates at construction time that the base SQL does not contain `ORDER BY`, `LIMIT`, `OFFSET`, or inline lock clauses.

**Generated SQL pattern:**

```sql
-- Page 0, page size 20
SELECT id, name FROM items WHERE status = $1 ORDER BY "name" ASC, "id" ASC LIMIT 20 OFFSET 0

-- Page 2, page size 15
SELECT id, name FROM items ORDER BY "created_at" DESC NULLS LAST, "id" ASC LIMIT 15 OFFSET 30
```

The count query is automatically wrapped as `SELECT COUNT(*) FROM (<base SQL>) _cnt`.

Obtained automatically via `PgSqlRepository.offsetPagedQuery()` / `PgSqlRepository.offsetPagedQuery(String)` — do not construct directly.

### `PgLockMode`

PostgreSQL row-level lock mode enum implementing `QueryClause`. Apply via `.queryClause(PgLockMode.xxx)` on a `Query` or `PagedQuery` builder.

**Lock strengths × wait policies:**

| Constant | SQL | Use case |
|----------|-----|----------|
| `FOR_UPDATE` | `FOR UPDATE` | Exclusive lock; waits for locked rows |
| `FOR_NO_KEY_UPDATE` | `FOR NO KEY UPDATE` | Weaker exclusive; allows FOR KEY SHARE |
| `FOR_SHARE` | `FOR SHARE` | Shared lock; blocks FOR UPDATE |
| `FOR_KEY_SHARE` | `FOR KEY SHARE` | Weakest; only blocks FOR UPDATE |
| `FOR_UPDATE_SKIP_LOCKED` | `FOR UPDATE SKIP LOCKED` | Work-queue pattern; skips locked rows |
| `FOR_NO_KEY_UPDATE_SKIP_LOCKED` | `FOR NO KEY UPDATE SKIP LOCKED` | |
| `FOR_SHARE_SKIP_LOCKED` | `FOR SHARE SKIP LOCKED` | |
| `FOR_KEY_SHARE_SKIP_LOCKED` | `FOR KEY SHARE SKIP LOCKED` | |
| `FOR_UPDATE_NOWAIT` | `FOR UPDATE NOWAIT` | Fails immediately if any row is locked |
| `FOR_NO_KEY_UPDATE_NOWAIT` | `FOR NO KEY UPDATE NOWAIT` | |
| `FOR_SHARE_NOWAIT` | `FOR SHARE NOWAIT` | |
| `FOR_KEY_SHARE_NOWAIT` | `FOR KEY SHARE NOWAIT` | |

```java
// Work-queue: lock rows, silently skip already-locked ones
this.<Job>query("SELECT id, payload FROM work_queue WHERE status = $1")
    .params(Tuple.of("pending"))
    .mapping(Job::fromRow)
    .queryClause(PgLockMode.FOR_UPDATE_SKIP_LOCKED)
    .list();
```

### `PgTableNames`

Builds the SQL reference for a table placed by `DbSchemas` (see `dev.vertique:vertique-db-core`). Framework
adapters and application repositories share it, so queries and migrations agree on the schema.

```java
public final class PgTableNames {
    public static String qualify(DbSchemas schemas, String instanceName, String table);
}
```

| Input | Result |
|-------|--------|
| `schemas` maps `instanceName` | the quoted schema and quoted table joined by a dot, for example `"jobs"."job_executions"` |
| no mapping for `instanceName` | the validated table name, unquoted and unqualified: `job_executions` |

- **Single-segment rule.** The table name and the mapped schema each match `[A-Za-z_][A-Za-z0-9_]{0,62}`:
  a letter or underscore first, then letters, digits or underscores, at most 63 characters. A dotted
  value is rejected, never split. Case is preserved.
- **Quoting and case.** A mapped schema quotes both segments, so case is preserved exactly. An unmapped
  name is returned unquoted, so PostgreSQL folds it to lower case: pass lowercase application table names
  to `qualify`, or a mapped and an unmapped deployment will address different tables.
- **Reserved schemas.** A mapped schema beginning with `pg_`, or equal to `information_schema`, is
  rejected. Table names carry no such restriction.
- **Exceptions.** `NullPointerException` for a null argument; `IllegalArgumentException` for an invalid
  table or schema segment. Call it when you build SQL — for an adapter, in its constructor — so a bad
  mapping fails before the first query. It never changes the connection's search path.

An application repository computes each reference once and uses it in its statements:

```java
this.orders = PgTableNames.qualify(schemas, "app", "orders");
```

Qualification covers only the SQL you build with it; statements that already name a schema stay
yours.

### `DbPostgresqlModule`

Dagger `@Module` that provides the PostgreSQL connection pool, exception mapper singleton, optional connection handler binding, and the database readiness health check.

```java
@Singleton
@Component(modules = {
    VertxModule.class,
    ConfigModule.class,
    RestModule.class,
    DbModule.class,
    DbPostgresqlModule.class,   // provides Pool, PgDbExceptionMapper
    DbFlywayModule.class,
    AppModule.class,
    ResourceModule.class
})
interface AppComponent {
    HttpVerticle httpVerticle();
    MigrationRunner migrationRunner();
}
```

**Bindings provided:**

| Type | Scope | Description |
|------|-------|-------------|
| `Pool` | `@Singleton` | PostgreSQL connection pool built from `DbPoolConfig` |
| `PgConnectOptions` | `@Singleton` | Connect options built from `DbPoolConfig` by the same factory as the pool, for components that need a dedicated connection (for example LISTEN/NOTIFY subscribers) |
| `PgDbExceptionMapper` | `@Singleton` | Pre-configured PostgreSQL exception mapper |
| `PoolConnectHandler` | `@BindsOptionalOf` | Optional; provide via `@Provides` to initialize new connections; its future must complete (see the db-core reference) |
| `HealthCheck` | `@IntoSet` `@Readiness` | `DatabaseHealthCheck`, contributed automatically |
| `ApplicationShutdownStep` | `@IntoSet` | Closes the `Pool` when the application stops, contributed automatically |

**Pool shutdown.** The module closes the pool it provides: its `ApplicationShutdownStep` runs in the `INFRA` phase at the lowest priority, so the other `INFRA` steps and the steps of every later phase run first. Verticles are undeployed after all shutdown steps, so a request that reaches a verticle in that window sees a closed pool. A component that runs the application's shutdown steps (the Vertique application runner does) releases the pool and its connections at stop; a component that does not run them keeps the previous behavior, where the pool is released only when Vert.x closes. Close a pool you create yourself with `Pool.close()`; the module closes only its own.

---

### `DatabaseHealthCheck`

Readiness probe that verifies database connectivity by executing `SELECT 1` against the pool. It is
contributed automatically as a `@Readiness` health check whenever `DbPostgresqlModule` is included —
no application wiring is required.

It reports under the name `database`, resolving to UP when the query succeeds and DOWN with the
failure's message otherwise, falling back to the failure's fully qualified class name when it has
no message.

---

## Configuration

Pool configuration comes from the `"db"` config section (see `DbPoolConfig` in `dev.vertique:vertique-db-core`). An omitted `port` (or `0`) uses the PostgreSQL default port, 5432; a negative port or one above 65535 fails startup with a `ConfigurationException` naming `db.port`.

```json
{
  "db": {
    "host": "localhost",
    "port": 5432,
    "database": "mydb",
    "user": "app",
    "password": "secret",
    "maxPoolSize": 10,
    "cachePreparedStatements": true,
    "properties": {
      "application_name": "my-service"
    }
  }
}
```

---

## Exception Mapper Pattern

Contribute `ExceptionMapper<T>` implementations for the database exception types you care about:

```java
// Map unique constraint violations to 409 Conflict
@Singleton
public class UniqueConstraintExceptionMapper
        implements ExceptionMapper<UniqueConstraintViolationException> {

    @Inject
    public UniqueConstraintExceptionMapper() {}

    @Override
    public Response toResponse(UniqueConstraintViolationException ex) {
        return Response.status(409)
                .entity(ProblemDetail.of(409, "Conflict", "Duplicate value"))
                .type("application/problem+json")
                .build();
    }
}

// Map connection failures to 503 Service Unavailable
@Singleton
public class ConnectionExceptionMapper implements ExceptionMapper<ConnectionException> {

    @Inject
    public ConnectionExceptionMapper() {}

    @Override
    public Response toResponse(ConnectionException ex) {
        return Response.status(503)
                .entity(ProblemDetail.of(503, "Service Unavailable", "Database unavailable"))
                .type("application/problem+json")
                .build();
    }
}

// Register in the app's ResourceModule:
@Provides @IntoSet
static ExceptionMapper<?> uniqueConstraintMapper(UniqueConstraintExceptionMapper m) { return m; }

@Provides @IntoSet
static ExceptionMapper<?> connectionMapper(ConnectionExceptionMapper m) { return m; }
```

---

## Dependencies

- `dev.vertique:vertique-db-core` — `DbExceptionMapper`, `AbstractSqlRepository`, `DbPoolConfig`, `PoolConnectHandler`
- `dev.vertique:vertique-core` — `HealthCheck`, `HealthCheckModule`, `ApplicationShutdownStep`, `ConfigurationException`
- `io.vertx:vertx-pg-client` — `PgBuilder`, `PgConnectOptions`, `PgException`
- `com.google.dagger:dagger`
- `jakarta.inject:jakarta.inject-api`
- `org.slf4j:slf4j-api`
- `org.projectlombok:lombok` (provided)
