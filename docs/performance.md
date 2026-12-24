# Performance

On a remote database, round trips dominate: one trip at 20 ms costs more than 1,000 times the CPU
work of a repository call. The rule here is that no single-entity or batch call may need more trips
than the same work written on `JdbcTemplate`.

## Trips per call

Measured on MariaDB 10.2 with Connector/J 3.5.9 behind a simulated 20 ms round trip.

| Call | Library | Plain `JdbcTemplate` |
|---|---|---|
| `save`, `updateFields`, `updateWhere` | 1 | 1, or 2 when a value is `null` |
| `findById`, `get`, `queryEntity`, `queryOne`, `querySlice`, `exists`, `count`, `delete` | 1 | 1 |
| `queryPage` | 1, or 2 past the last row | 1 with the total in the same statement, otherwise 2 |
| `insertAll`, `updateAll`, 100 rows with `null` values | 1 | 2 |
| `updateAll`, `deleteAll` with `@Version`, 100 rows | 1 on MariaDB and PostgreSQL, otherwise 1 per row | 1 to 2, unchecked |
| `saveAll`, 100 rows | 100 | 100 |

`saveAll` calls `save` for each entity. Use `insertAll` or `updateAll` when generated keys are not
needed. `RelationLoader` issues one query per relation, never one per parent.

## The hidden trip behind `null`

For an untyped `null` argument, Spring asks the driver for the parameter type, and MariaDB
Connector/J answers by preparing the statement on the server. PostgreSQL and MySQL do not pay this
trip. The library avoids it for its own statements. For direct `JdbcTemplate` calls, turn it off for the whole application:

```
-Dspring.jdbc.getParameterType.ignore=true
```

or put `spring.jdbc.getParameterType.ignore=true` in a `spring.properties` file at the classpath
root (not Spring Boot's `application.properties`). The `generateSimpleParameterMetadata` URL option
belongs to MySQL Connector/J and has no effect on the MariaDB 3.x driver.

## CPU per row

Times for 500 rows from in-memory HSQLDB on JDK 17; compare the columns, not the absolute values.

| Read | Library | Spring mapper | Hand-written `RowMapper` |
|---|---|---|---|
| `queryEntity`, 13 columns | about 600 µs | about 600 µs | about 115 µs |
| `queryEntity` with two `@Ref` | about 660 µs | - | about 145 µs |
| `queryProjection` to a record | about 55 µs | about 3,000 µs | about 43 µs |

Entities are mapped by Spring's `BeanPropertyRowMapper`, so prefer a record projection for large
lists. `queryProjection` finds each column once per query, where `DataClassRowMapper` searches again
on every row and catches an exception for each `snake_case` column.

`PersistableRowMapper.of(...)` finds its columns once per query inside `query`, `queryRows`, and
`queryRow`. Called by hand from another mapper, it has to look them up for each row.

## Pages with a total

Entity `queryPage` reads the total with a scalar subquery. `COUNT(*) OVER()` also takes one trip, but
the database then builds every matching row before it applies the limit. Medians for 25 rows with a
20 ms round trip:

| Matching rows | Subquery | `COUNT(*) OVER()` | Two queries |
|---|---|---|---|
| 501, MariaDB 10.2 | 22 ms | 22 ms | 42 ms |
| 20,079, MariaDB 10.2 | 23 ms | 48 ms | 44 ms |
| 256,000, MariaDB 10.2 | 37 ms | 355 ms | 58 ms |
| 256,000, PostgreSQL 19 | 27 ms | 81 ms | 48 ms |

Use the subquery form in projection SQL too, and keep `COUNT(*) OVER()` for grouped results. When the
screen only needs "next", `querySlice` skips the count.

## Around the call

- A transaction adds two trips, so group statements in one transaction rather than one each.
- A pool that validates idle connections adds a trip to the first call after the idle limit.

## Measuring

```sh
./gradlew roundTrips   # needs DEMO_JDBC_URL, DEMO_JDBC_USER, DEMO_JDBC_PASSWORD
./gradlew jmh          # CPU only, in-memory; for example --args="find.* -prof gc"
```

`roundTrips` puts a latency proxy in front of the database, works on a session-temporary table, and
fails when a call exceeds its budget. Try another driver with `-PmariadbDriverVersion=3.5.11`.
`NetworkCostTest` guards the same budgets in the normal test run, without a database.
