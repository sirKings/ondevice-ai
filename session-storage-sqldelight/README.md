# SQLDelight session storage

This module persists complete source turns and derived summaries in SQLite on
JVM, Android, and iOS. SQLDelight 2.4.1 generates the common queries. Session,
turn, and summary fields use separate columns and rows; a whole conversation is
never stored in one Android `CursorWindow` row.

```kotlin
// Construct and initialize the platform driver on a worker dispatcher.
val driver = AndroidSqliteDriver(SqlDelightSessionStore.schema, context, "sessions.db")
val store = SqlDelightSessionStore(driver, ownsDriver = true)
```

Applications choose their driver and database location. JVM can use
`JdbcSqliteDriver(url, Properties(), SqlDelightSessionStore.schema)`; iOS can use
`NativeSqliteDriver(SqlDelightSessionStore.schema, "sessions.db")`. This module
exposes the schema through the runtime interface. SQLDelight 2.4.1 generates
public declarations in the reserved `.internal` package; they are implementation
details, excluded from the supported ABI profile, and must not be used by callers.
Platform driver dependencies belong to the application unless supplied
transitively by its other modules. Initialize/migrate the driver with this schema
before giving it to the store.

Each store serializes its operations on an injectable worker dispatcher, which
defaults to `Dispatchers.IO`. A driver belongs to one store; do not concurrently
use the same driver from another store or raw SQL. Independent driver instances
can address the same file. Configure the platform driver's busy timeout for
cross-connection write contention. SQLite errors become content-free `IO`
failures without SQL, paths, payloads, or exception causes. Driver logging is
application configuration and must also respect the application's privacy policy.

Creation requires revision zero, no turns, and no summary. Recreating an ID must
use a fresh generation identifier. Every subsequent mutation compares both
generation and revision inside one transaction. A conditional write acquires the
write transaction before any snapshot reads; its immediately following
`changes()` result decides whether the caller owns that version. A mismatch
returns the current version without changing source data. No coroutine suspension
or model work runs within a transaction.

Append retains every source turn. Summary replacement or clearing changes only
derived memory and increments the revision once. Loading reconstructs and
validates the complete model, including source digests and summary lineage. The
read uses a transaction so concurrent writers cannot mix rows between snapshots,
including Android's multiple cursor windows.

Before reading text rows, a separate count probe examines at most 10,001 entries
and rejects excess history before scanning its contents. In the same transaction,
SQL then preflights the source/summary text byte total, individual cell sizes,
and SQLite storage types. Stored histories exceeding
10,000 turns or 32 MiB of UTF-8 content are rejected before hydration. Per-cell
byte ceilings are three times their domain UTF-16 character limits, followed by
the domain's exact character and Unicode checks. Reads select text and metadata
as BLOBs and decode UTF-8 strictly in common code, so driver string replacement
cannot conceal malformed stored bytes. Numeric storage types and integer ranges
are checked before driver conversion can truncate fractional or overflowing values.
The source model additionally
limits instructions plus source text to 8,388,608 characters. Invalid stored
models report `CORRUPT`; bounded-read and capacity exhaustion report
`LIMIT_EXCEEDED`. Invalid caller mutation arguments remain application errors.

`close()` waits for current work and prevents further operations. It closes the
driver only when `ownsDriver = true`; the default leaves driver ownership with
the caller. Cancellation observed before the transaction commit rolls back its
changes. Cancellation racing a completed commit cannot undo that durable commit;
reload the version before retrying. SQLite storage is not encrypted by this
module; applications select encrypted drivers and backup policies when needed.

## Schema maintenance and verification

The `.sq` file describes the latest schema. The committed `schema/1.db` is the
initial schema snapshot, built from that exact DDL. There is no invented upgrade
for version one. Future changes add `<old-version>.sqm` files and update the
latest CREATE statements. Keep `verifyMigrations = true`; the Gradle `check` task
runs SQLDelight migration verification. The schema snapshot can be regenerated
with `generateCommonMainSessionDatabaseSchema` when intentionally updating the
baseline. Existing release snapshots must be retained for migration verification.

Tests use real file-backed JDBC SQLite, including independent writers, reopen,
stale generations, source and summary round trips, SQL-trigger rollback, malformed
stored records, and capacity limits. iOS tests use real native SQLite files and
reopen them after teardown. These are synthetic storage tests; Android device
coverage and operating-system backup/encryption behavior require application
integration tests.

References: [SQLDelight multiplatform drivers](https://github.com/sqldelight/sqldelight/blob/2.4.1/docs/multiplatform_sqlite/index.md),
[migration verification](https://github.com/sqldelight/sqldelight/blob/2.4.1/docs/common/migrations.md),
[Android coherent reads](https://github.com/sqldelight/sqldelight/blob/2.4.1/docs/android_sqlite/transactions.md),
and [SQLite connection-local change counts](https://sqlite.org/c3ref/changes.html).
