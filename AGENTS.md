# AGENTS.md

## Purpose
Repo-local instructions for coding agents in `goodenough-jdbc` (4.x).

## Read First
- [`llm.md`](./llm.md) is the durable LLM contract and reference file.
- `goodenough-jdbc` is a schema-first layer **on top of** `spring-jdbc`, not a heavy ORM.
- Do **not** default to raw `JdbcTemplate` (`jdbc.query` / `jdbc.update`) for standard CRUD,
  entity reads, DTO projections, or `IN` filters — follow the routing table in `llm.md`.

## Agent Behavior
- Prefer these over raw `JdbcTemplate` calls:
  - `BaseRepository`: `save`, `updateFields`, `updateWhere`, `delete`, `findById`, `queryEntity`,
    `queryOne`, `queryPage`, `querySlice`, `count`.
  - `JdbcQueries`, its superclass, usable directly for read-only or cross-table repositories:
    `queryProjection`, `queryProjectionOne`, `queryPage`, `querySlice`, `queryRows`, `queryRow`.
  - `SqlQuery` (`fragment`, `statement`, `whereIn`), `PersistableRowMapper` (Spring `RowMapper<E>`),
    and `RelationLoader`.
- Never emit legacy `SqlQuery.raw(...)` or `SqlRowSet`-based mappers (`PersistableMapper` was
  removed in 4.0); use Spring's standard `RowMapper<T>` with `ResultSet`.
- Inside nested Java lambdas that cannot throw checked `SQLException` (such as
  `Map.computeIfAbsent`), use `PersistableRowMapper.of(...).mapRowUnchecked(rs, rowNum)`.
- Treat `SchemaValidator.assertMappings(...)` as the default check for mapping drift.
- Keep collection loading explicit; do not assume lazy loading or automatic relationship persistence.
- Keep SQL explicit, parameterized, and readable.

## Safety Rules
- Preserve the schema-first design.
- Do not hide transactions, migrations, or relation loading behind new layers unless explicitly asked.
- When changing persistence code, verify the entity mapping rules in `llm.md` first.
- Run `./gradlew check` (Gradle 9.8.1 runs on Java 17–25; bytecode targets Java 17) to verify compilation,
  Spotless, Checkstyle, tests, and the 95% JaCoCo line-coverage gate.

## Fast Recall
If a task mentions:
- `repository` or `query`: follow the mandatory routing table and query patterns in `llm.md`.
- `paging` or `page` or `slice`: use `queryPage` / `querySlice`; never write `LIMIT`/`OFFSET` inside raw SQL passed to them, and use a scalar subquery `(SELECT COUNT(*) ...) AS total_count` (not `COUNT(*) OVER()`) for large ungrouped projection pages.
- `mapping` or `entity`: follow the annotation, `@Write`, `@Ref`, `@Version`, and key rules in `llm.md`.
- `joins` or `relations`: use Spring `RowMapper<T>` with `ResultSet` or `RelationLoader` + `whereIn`.
- `schema drift`: run or update `SchemaValidator` checks.
- `upgrading` or `porting`: check the 4.1.0 porting gotchas in `llm.md` and `CHANGELOG.md`.
