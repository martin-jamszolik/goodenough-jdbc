# AGENTS.md

## Purpose
Repo-local instructions for coding agents in `goodenough-jdbc` (4.x).

## Read First
- [`llm.md`](./llm.md) is the durable LLM contract and reference file.
- `goodenough-jdbc` is a schema-first layer **on top of** `spring-jdbc`, not a heavy ORM.
- Do **not** default to raw `JdbcTemplate` (`jdbc.query` / `jdbc.update`) for standard CRUD,
  entity reads, DTO projections, or `IN` filters — follow the routing table in `llm.md`.

## Agent Behavior
- Prefer `BaseRepository` (`save`, `updateFields`, `delete`, `get`, `queryEntity`, `queryOne`,
  `count`), `JdbcQueries` (superclass of `BaseRepository`, usable directly for read-only/cross-table
  repositories via `queryProjection`, `queryProjectionOne`, `queryRows`, `queryRow`), `SqlQuery`
  (`fragment`, `statement`, `whereIn`), `PersistableRowMapper` (Spring `RowMapper<E>`), and
  `RelationLoader` over raw `JdbcTemplate` calls.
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
- Run `./gradlew check` (Gradle 8.14.3 runs on JDK 17/21 because `google-java-format 1.28.0` requires Java 17+, while the toolchain compiles and tests on Java 11 / Spring 5.3) to verify compilation, Spotless, Checkstyle, tests, and the 95% JaCoCo line-coverage gate.

## Fast Recall
If a task mentions:
- `repository` or `query`: follow the mandatory routing table and query patterns in `llm.md`.
- `mapping` or `entity`: follow the annotation, `@Write`, `@Ref`, and key rules in `llm.md`.
- `joins` or `relations`: use Spring `RowMapper<T>` with `ResultSet` or `RelationLoader` + `whereIn`.
- `schema drift`: run or update `SchemaValidator` checks.
