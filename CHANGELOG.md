# Changelog

## 4.1.0

Goal: no mapping or query that the library accepts may silently read, write, or validate the wrong
thing.

### May need action when upgrading

- **Ambiguous `@Ref` is rejected.** A bare `@Ref` maps to the referenced entity's key column. If that
  is also the entity's own primary key, as with `id` on both tables, the foreign key used to overwrite
  the row's identity. Name the column with `@Ref @Named("customer_id")` or `@Ref("customer_id")`.
- **`SchemaValidator` checks the table your SQL reaches.** It looked in every schema or database the
  user could see, so a column missing here could be satisfied by a same-named table elsewhere.
  Expect newly reported drift. It also reports two properties writing one column. Views and
  property-level `@PrimaryKey` no longer fail.
- **`save()` throws `IllegalStateException` directly** when no row was updated, like `updateFields()`
  and `delete()`. It was wrapped in a plain `RuntimeException`.
- **Enums are bound by `name()`** instead of being passed to the driver unconverted.
- **Keys of entities without `@PrimaryKey` must be plain or quoted column names.** They reach SQL
  text and could come from deserialized JSON.
- **`count(SqlQuery)` rejects `orderBy`, `groupBy`, `having`, `limit`, and `offset`.** Those clauses
  either broke `SELECT COUNT(*)` or returned empty results. Pass a filter-only query or call
  `query.forCount()`.

### Fixed

- A fragment containing `OR` is parenthesized when combined with other conditions, so it no longer
  changes the meaning of its neighbours.
- A fragment ending in a `--` or `#` comment no longer swallows the conditions after it.
- `queryProjection(..., String.class)` returned empty strings, and other simple types threw. Simple
  types now read the selected column.
- `@Named` properties convert the same way for `SELECT *` as for generated selects, including enums,
  `Double`, `Short`, `BigDecimal`, and `Instant`.
- A reference property may have the same name as its column.
- `save()` fills a null mapped key property from the generated key, and updates no longer try to set
  an unset key property to `NULL`.
- Backslashes in string literals, such as `ESCAPE '\'`, no longer cause a false placeholder mismatch.
- A grouping or ordering `clause(...)` that would render before `WHERE` fails with the method to use.

### Added

- `@Version` optimistic locking for `save`, `updateFields`, `delete`, `updateAll`, and `deleteAll`,
  using Spring's `OptimisticLockingFailureException`. The last two batch versioned entities only
  on MariaDB and PostgreSQL, because other drivers may not report batch counts.
- `updateWhere`, `deleteWhere`, `deleteById`, and `executeUpdate`. The first two refuse to run without
  a `WHERE` condition.
- `findById`, and overloads of `get`, `queryEntity`, `queryOne`, `exists`, and `count` that infer the
  entity class from the repository.
- `SqlQuery.scope` for filters that no `orWhere` can widen, plus `groupBy` and `having`.
- `Page<T>` and `Slice<T>` pagination via `queryPage` and `querySlice` on `BaseRepository` and
  `JdbcQueries`, plus `SqlQuery.copy()`, `withoutPaging()`, and `forCount()`. Entity `queryPage`
  uses `COUNT(*) OVER()` for a single round trip on databases that support it (MariaDB 10.2+,
  PostgreSQL, MySQL 8+, SQL Server, Oracle, SQLite, H2) and falls back only when an out-of-range
  offset yields zero rows. `JdbcQueries.queryPage` extracts `total_count` (or a custom alias) from
  explicit SQL without requiring a `totalCount` field on the projection DTO.

### Performance

- A `null` value no longer costs an extra network round trip on MariaDB, in single writes, batches,
  or query parameters.
- Mapping metadata is cached, so generating SQL no longer repeats annotation lookups on every call.
- Rows are mapped without repeated reflection, and columns are located once per query. Projections to
  records and immutable data classes no longer pay for a caught exception per column and row.
- `exists` selects a constant instead of loading and mapping the row.

### Build

- `./gradlew roundTrips` and `./gradlew jmh` compare the library with plain `JdbcTemplate`. See
  `docs/performance.md`.
- CI runs the tests on Java 25, not only the build, and also against Spring Framework 7.
