# Performance

On a remote database, round trips dominate: one trip at 20 ms costs more than 1,000 times the CPU
work of a repository call. The rule here is that no single-entity or batch call may need more trips
than the same work written on `JdbcTemplate`.

## Trips per call

Measured on MariaDB 10.2 with Connector/J 3.5.9 behind a simulated 20 ms round trip.

| Call | Library | Plain `JdbcTemplate` |
|---|---|---|
| `save`, `updateFields`, `updateWhere` | 1 | 1, or 2 when a value is `null` |
| `findById`, `get`, `queryEntity`, `queryOne`, `exists`, `count`, `delete` | 1 | 1 |
| `insertAll`, `updateAll`, 100 rows with `null` values | 1 | 2 |
| `updateAll`, `deleteAll` with `@Version`, 100 rows | 1 on MariaDB, otherwise 1 per row | 1 to 2, unchecked |
| `saveAll`, 100 rows | 100 | 100 |

`saveAll` calls `save` for each entity. Use `insertAll` or `updateAll` when generated keys are not
needed. `RelationLoader` issues one query per relation, never one per parent.

## The hidden trip behind `null`

For an untyped `null` argument, Spring asks the driver for the parameter type, and MariaDB
Connector/J answers by preparing the statement on the server. The library avoids this for its own
statements. For direct `JdbcTemplate` calls, turn it off for the whole application:

```
-Dspring.jdbc.getParameterType.ignore=true
```

or put `spring.jdbc.getParameterType.ignore=true` in a `spring.properties` file at the classpath
root (not Spring Boot's `application.properties`). The `generateSimpleParameterMetadata` URL option
belongs to MySQL Connector/J and has no effect on the MariaDB 3.x driver.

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
