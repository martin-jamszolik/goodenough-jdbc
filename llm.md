# goodenough-jdbc (4.x) — LLM Agent Instructions

## Overview
Lightweight schema-first JDBC library built **on top of** `spring-jdbc` (Java 17+, Spring Framework 6+).
It maps annotated entities to existing tables and provides repository CRUD, partial writes (`@Write`,
`updateFields`), a positional query DSL (`SqlQuery` including `whereIn`), DTO/record projections,
Spring `RowMapper<T>` integration over real `ResultSet`s, explicit relation loaders, and
`SchemaValidator`.

**Version check first.** This file describes **4.1.0**. If the project pins another version, read
`https://raw.githubusercontent.com/martin-jamszolik/goodenough-jdbc/v<version>/llm.md` instead.
Added in 4.1.0: `findById`, `deleteById`, `updateWhere`, `deleteWhere`, `executeUpdate`, `@Version`,
`Page`/`Slice` (`queryPage`, `querySlice`), `SqlQuery` `scope`/`groupBy`/`having`/`copy`/`forCount`/
`withoutPaging`/`withLimit`/`withPaging`/`withKeyOrder`, simple-type projections, `@Ref("column")`
on entity references, and the `get`/`queryEntity`/`queryOne`/`count`/`exists` overloads without a
`Class` argument.

## Mandatory Decision Rule (read before writing any SQL)

`goodenough-jdbc` wraps `spring-jdbc`. Do **not** treat `JdbcTemplate` as the default API just
because `protected final JdbcTemplate jdbc` is in scope. Follow this routing table for all new code:

| Task | Use (`goodenough-jdbc`) | Do NOT use |
| --- | --- | --- |
| Single-table INSERT / UPDATE / DELETE | `save()`, `updateFields()`, `delete()` | `jdbc.update(...)` |
| Batch single-table writes | `insertAll()`, `updateAll()`, `deleteAll()` | `jdbc.batchUpdate(...)` |
| Update / delete many rows by condition | `updateWhere(Map.of("property", value), where)`, `deleteWhere(where)` | Loading rows and saving them in a loop, `jdbc.update(...)` |
| Delete one row by PK without loading it | `deleteById(id)` | `jdbc.update("DELETE ...")` |
| Upsert, `n = n + 1`, `INSERT ... SELECT` | `executeUpdate(SqlQuery.statement(...))` | `jdbc.update(...)` |
| Concurrent edits (lost-update protection) | `@Version` property + `save()` / `updateFields()` / `delete()` | Hand-written `AND revision = ?` |
| Single-table read by PK | `findById(id)`; composite: `get(Key.of(...).add(...))` | `jdbc.queryForObject(...)` |
| Single-table filtered read / count | `queryEntity(new SqlQuery().where(...))`, `queryOne(...)`, `count(...)` | `jdbc.query(...)` |
| Paged list with total count (1 trip) | `queryPage(filter, limit, offset)` (entity) or `queryPage(statement, Dto.class, limit, offset)` (projection with `total_count`) | Two queries (`count` + `queryEntity`), or adding a `totalCount` field to the DTO |
| "Next" / infinite-scroll / keyset page (no total) | `querySlice(query, limit)` (entity or projection) | Manual `limit(n + 1)` + trimming |
| Dynamic `IN (...)` filter | `new SqlQuery().whereIn("col", ids)` / `andWhereIn` / `orWhereIn` / `conditionIn` | Hand-built `"?,?,?"` strings |
| DTO / record / Kotlin `data class` read (including JOINs) | `queryProjection(SqlQuery.statement(...), Dto.class)` / `queryProjectionOne(...)` | `jdbc.query(sql, (rs, i) -> new Dto(...))` |
| One value or one column (`String`, `Long`, enum, date) | `queryProjectionOne(SqlQuery.statement(...), Long.class)` / `queryProjection(...)` | `jdbc.queryForObject(...)` |
| Custom multi-table `ResultSet` mapping | `query(SqlQuery.statement(...), rowMapper)` / `queryRows(...)` / `queryRow(...)` | `jdbc.query(sql, rowMapper)` |
| Read-only / cross-table / reporting repository (no primary entity) | Extend or inject `JdbcQueries` (`queryProjection`, `queryRows`, `queryRow`) | Dummy `BaseRepository<FakeEntity>` or raw `JdbcTemplate` |
| Mapping an entity inside `computeIfAbsent` / Java `Function` | `PersistableRowMapper.of(E.class).mapRowUnchecked(rs, rowNum)` | `SqlRowSet` or `try/catch` boilerplate |
| Loading child collections for parent rows | `RelationLoader.attachOneToMany(...)` | N+1 loops or manual grouping |
| Verifying entity mappings against schema | `SchemaValidator.assertMappings(dataSource, ...)` | Manual column-name assertions |

### Allowed direct `JdbcTemplate` (`jdbc`) escape hatches
Drop down to `jdbc` when the library has no method for the operation, for example:
1. DDL, stored procedures, and driver-specific calls.
2. Streaming very large results (`jdbc.queryForStream(...)`).

Locking reads are not an exception: append `FOR UPDATE` to a `fragment` or `statement`.

When you use an escape hatch, leave a one-line comment explaining why. Do **not** copy raw
`jdbc.query(...)` from older neighboring methods when writing new standard reads or writes.

### Do Not vs Do Instead

```java
// DO NOT: bypass BaseRepository with raw JdbcTemplate & manual KeyHolder/DataClassRowMapper
jdbc.update("UPDATE orders SET status = ? WHERE id = ?", status, id);
List<OrderSummary> rows = jdbc.query(
    "SELECT id, total FROM orders WHERE customer_id = ?",
    DataClassRowMapper.newInstance(OrderSummary.class),
    customerId);

// DO INSTEAD: use goodenough-jdbc directly
Order order = new Order();
order.setRefs(Key.of("id", id));
order.setStatus(status);
orderRepository.updateFields(order, "status");

List<OrderSummary> rows = orderRepository.queryProjection(
    SqlQuery.statement(
        "SELECT id, total FROM orders WHERE customer_id = ?",
        customerId),
    OrderSummary.class);
```

### Traps that compile but are wrong
- **`@Ref` with `id` primary keys.** A bare `@Ref Customer customer` maps to the *target's* key
  column. When both tables use `id`, name the foreign key: `@Ref @Named("customer_id")`. Since 4.1.0
  the ambiguous form throws. Two references to one table also need explicit, different columns.
- **`orWhere` is an alternative to everything before it**, as in SQL:
  `where(tenant).andWhere(a).orWhere(b)` means `(tenant AND a) OR b`. Put tenant, ownership, and
  soft-delete filters in `scope(...)`, which no `orWhere` can widen.
- **`GROUP BY` through `clause(...)`** would render before `WHERE`. Use `groupBy(...)`/`having(...)`.
- **JOINs whose tables share a column name** (`id`, `name`): `SELECT *` makes `PersistableRowMapper`
  read the first match for every entity. Alias columns and use `queryProjection`.
- **`queryEntity` fragments with a JOIN** can be ambiguous: the generated select list is unqualified.
  Filter with `WHERE EXISTS (...)`, or use a full statement.
- **Never bind `refs` from an untrusted request body into `save`/`delete`.** It selects the row.

### Common 3.x / 4.0 → 4.1.0 porting gotchas
- **From 3.x:** `PersistableMapper<T>` and `SqlRowSet` wrapping were **removed in 4.0**. Use
  Spring's standard `org.springframework.jdbc.core.RowMapper<T>` directly over `java.sql.ResultSet`
  (including `rs.getObject("col", LocalDate.class)`, `LocalDateTime.class`, `UUID.class`, etc.).
- **Legacy `SqlQuery.raw(...)`:** Never emit it in new code. Use `SqlQuery.fragment(...)` for
  entity methods and `SqlQuery.statement(...)` for projections/custom `RowMapper` methods.
- **No manual `DataClassRowMapper` / `GeneratedKeyHolder`:** `queryProjection` and `save()` already
  manage them, and `queryProjection` maps records and immutable data classes faster than Spring's
  `DataClassRowMapper` (see `docs/performance.md`).
- **Porting paginated queries to `queryPage` / `querySlice`:**
  - Strip any trailing `LIMIT`/`OFFSET` from raw SQL—`queryPage` and `querySlice` append their own
    and a duplicate `LIMIT` will fail.
  - For raw `querySlice` on MySQL/MariaDB, do not end raw SQL with `OFFSET n` (appending `LIMIT`
    after `OFFSET` is invalid); use a keyset `WHERE` or a composed `SqlQuery` with `.offset(n)`.
  - For large ungrouped projection pages, prefer a scalar subquery
    `(SELECT COUNT(*) FROM ... WHERE ...) AS total_count` over `COUNT(*) OVER()` (up to 10× faster
    on MariaDB 10.2 / 3× on Postgres). Keep `COUNT(*) OVER()` for `GROUP BY` pages.
  - Delete any synthetic `totalCount` field from DTOs/entities; `queryPage` reads `total_count`
    directly from the `ResultSet`.
  - `Page` and `Slice` intentionally omit `isEmpty()` so Jackson 2/3 round-trips cleanly—use
    `page.items().isEmpty()`.
  - `BaseRepository.queryPage` and `querySlice` have no `Class<E>` overload. Concrete subclasses
    (`OrderRepo extends AppRepo<Order>`) infer the entity; a generic repository instantiated directly
    (`new AppRepo<Order>(jdbc)`) must pass the class to `super(jdbc, entityClass)`.
- **Stricter 4.1.0 rejections when upgrading existing apps:**
  - Bare `@Ref` colliding with `@PrimaryKey("id")` now throws—add `@Named("fk_col")` or `@Ref("fk_col")`.
  - `SchemaValidator` now scopes to the connection's current schema (`@Named("schema.table")` for
    others) and rejects duplicate writable mappings to the same column.
  - `count(SqlQuery)` rejects `orderBy`, `limit`, `offset`, `groupBy`, `having`, and trailing
    `clause(...)`—call `count(query.forCount())`, or use a statement for grouped counts.
  - `save()` throws `IllegalStateException` directly (not wrapped in `RuntimeException`) on 0
    affected rows, and `OptimisticLockingFailureException` when `@Version` is stale.
  - Enums bind via `Enum.name()`. On PostgreSQL native `ENUM` columns without
    `stringtype=unspecified` in the JDBC URL, `save()` fails; add it. Cast (`?::my_enum`) only in
    hand-written SQL.
  - Direct `jdbc.update(...)` / `jdbc.query(...)` escape hatches on MariaDB still pay an extra round
    trip on `null` unless `spring.jdbc.getParameterType.ignore=true` is set in classpath-root
    `spring.properties` (not `application.properties`).

---

## Core Concepts

### Entity Creation
Entities implement `Persistable` (or extend `Model`). Use annotations for mapping:

```java
@Named("table_name")     // Optional: custom table name (defaults to snake_case of class)
@PrimaryKey("pk_column") // Required: primary key column name
public class MyEntity extends Model {

    @Named("db_column")  // Map field to non-standard column name
    private String fieldName;

    @Ref @Named("other_id") // Foreign-key column; may be omitted only when it has the
    private OtherEntity other; // same name as OtherEntity's PK and differs from this PK

    @Version             // Optional optimistic-lock counter (Long, Integer, or Short)
    private Long revision;

    @Ref(value = "fk_column", label = "display_column") // FK with optional label on JOIN reads
    private RefValue lookupRef;

    @Skip                // Exclude from SELECT, INSERT, and UPDATE
    private String transientField;

    // Getters/setters required - annotations work on methods too
}
```

**Key Rules:**
- `@Named` on class = table name; on field/getter = column name.
- Default column mapping: `camelCase` → `snake_case`.
- In Kotlin entities, prefer explicit `@field:` targets (`@field:Named`, `@field:PrimaryKey`,
  `@field:Write`, `@field:Ref`) so reflection always sees annotations consistently.
- `@Ref` on `Persistable` type = foreign key reference (stores only the key). Its column is
  `@Named("fk")`, else `@Ref("fk")`, else the target's single primary-key column.
- Entities and `@Ref` targets need a no-argument constructor. Add one next to any other constructor.
- Prefer no key property at all: `Model` already carries identity (`getId()`, `getIdentifier()`). If
  you map one, `save()` fills it from the generated key when it is null.
- Enums are written by `name()` and read back by name. Map ordinal columns as integers.
- `@Version`: inserts start a null version at 0; updates write `version + 1` and match the loaded
  version. A stale write throws `OptimisticLockingFailureException` and leaves the entity unchanged.
- `@Ref` on `RefValue` = foreign key value with optional display metadata; no automatic label lookup.
- Repeat `@PrimaryKey` on the entity for every composite-key column, in database key order.
- Mapped getters/fields are inherited; the nearest annotated class supplies table and key metadata.
- Saving a null `@Ref` writes SQL `NULL` rather than leaving the previous foreign key unchanged.
- `@Write(insertable = true, updatable = true)` controls generated writes only; fields/getters
  remain readable and schema-validated. Use `false` for database-managed or insert-only columns.
- Collection-valued getters are ignored by generated select/insert/update SQL by convention.
- `Model` provides `Key getRefs()/setRefs()` and numeric `Long getId()/setId()` conveniences.
- Use `getIdentifier()`, `Key.value(...)`, or typed variants for UUID and String identifiers.
- Getters/setters are required for mapped properties and relation fields.

### Alternative: Implement Persistable Directly
```java
@PrimaryKey("my_key")
public class MyEntity implements Persistable {
    private Key key = Key.None;

    @Override public Key getRefs() { return key; }
    @Override public void setRefs(Key refs) { this.key = refs; }
    // fields and getters/setters...
}
```

## Repository Usage

### Basic Repository
```java
public class MyRepository extends BaseRepository<MyEntity> {
    public MyRepository(JdbcTemplate db) { super(db); }
}
// Or inline: var repo = new BaseRepository<MyEntity>(jdbcTemplate) {};
```

### Read-Only / Reporting Repository (`JdbcQueries`)
`BaseRepository<E>` extends `JdbcQueries`. For cross-table or read-only repositories with no
primary entity, extend or inject `JdbcQueries` directly instead of creating a dummy entity:

```java
public class OrderReportRepository extends JdbcQueries {
    public OrderReportRepository(JdbcTemplate db) { super(db); }

    public List<OrderSummary> findForCustomers(List<Long> customerIds) {
        return queryProjection(
            new SqlQuery()
                .selectColumns("o.id AS id", "c.name AS customerName")
                .from("orders o")
                .join("INNER JOIN customer c ON c.id = o.customer_id")
                .whereIn("o.customer_id", customerIds),
            OrderSummary.class
        );
    }
}
```

### CRUD Operations
```java
// CREATE - returns generated (or assigned) key
MyEntity entity = new MyEntity();
entity.setName("Test");
entity.setOther(new OtherEntity("other_key", 1L)); // FK reference
Optional<Key> key = repository.save(entity);

// READ by key
Optional<MyEntity> found = repository.findById(1L);
Optional<MyEntity> composite = repository.get(Key.of("tenant_id", 7L).add("code", "A"));

// UPDATE - automatic when entity has refs set
found.get().setName("Updated");
repository.save(found.get()); // updates because isNew() == false

// Selected UPDATE: complete refs required; Java/Kotlin property names, not column names.
repository.updateFields(found.get(), "name", "other");
// Selected null writes NULL; unselected values are untouched and need not be loaded.

// DELETE
repository.delete(entity);            // uses entity.getRefs(), checks @Version
boolean existed = repository.deleteById(1L); // unconditional

// MANY ROWS - keys are Java property names; returns the affected count; WHERE is mandatory
repository.updateWhere(
    Map.of("status", "closed"),
    new SqlQuery().where("customer_id = ?", customerId));
repository.deleteWhere(new SqlQuery().where("expires_at < ?", now));

// ANY OTHER DML
repository.executeUpdate(
    SqlQuery.statement("UPDATE counter SET n = n + ? WHERE id = ?", 1, id));
```

The entity type comes from the subclass declaration. A repository that is itself generic must call
`super(jdbc, entityClass)`; otherwise the class-free methods throw. `Map.of` rejects nulls, so use a
`HashMap` to write SQL `NULL` with `updateWhere`. Conditions accept no joins, grouping, or offset;
use `WHERE EXISTS (...)` or `executeUpdate`. `orderBy`/`limit` pass through for databases that allow
them in `UPDATE`/`DELETE`.

### Query Operations
```java
// Simple entity query with fragment
List<MyEntity> results = repository.queryEntity(
    new SqlQuery().where("status = ?", "active"),
    MyEntity.class
);

// Complex conditions + pagination
List<MyEntity> results = repository.queryEntity(
    new SqlQuery()
        .scope("tenant_id = ?", tenantId) // always ANDed: WHERE tenant_id = ? AND (... OR ...)
        .where("status = ?", "active")
        .andWhereIn("region", List.of("east", "west"))
        .orWhere("priority = ?", "high")
        .orderBy("created_date", SqlQuery.Direction.DESC)
        .paginate(20, 40), // limit 20, offset 40
    MyEntity.class
);

// Page with total count, in one round trip. Ties are ordered by primary key automatically.
Page<MyEntity> page = repository.queryPage(
    new SqlQuery()
        .scope("tenant_id = ?", tenantId)
        .where("status = ?", "active")
        .orderBy("created_date", SqlQuery.Direction.DESC),
    20, // limit
    40  // offset
);

// "Next" only, no total: works with offset or a keyset WHERE
Slice<MyEntity> slice = repository.querySlice(
    new SqlQuery()
        .scope("tenant_id = ?", tenantId)
        .where("id > ?", lastSeenId)
        .orderBy("id", SqlQuery.Direction.ASC),
    20
);

// Projection page: select the total as total_count; the DTO does not need that field.
// Repeat the filter in the subquery, and sort by a unique column last.
Page<MySummary> summaryPage = repository.queryPage(
    SqlQuery.statement(
        """
        SELECT id, display_name AS name,
               (SELECT COUNT(*) FROM my_entity WHERE status = ?) AS total_count
        FROM my_entity WHERE status = ? ORDER BY display_name, id
        """,
        "active", "active"),
    MySummary.class,
    20,
    40
);

// Single-result entity read
Optional<MyEntity> one = repository.queryOne(
    new SqlQuery().where("id = ?", 1L),
    MyEntity.class
);

// Ad-hoc scalar / DTO reads (complete SQL statements only)
Optional<String> status = repository.queryProjectionOne(
    new SqlQuery()
        .selectColumns("status")
        .from("my_entity")
        .where("id = ?", 1L),
    String.class
);

List<MySummary> summaries = repository.queryProjection(
    new SqlQuery()
        .selectColumns("id as id", "display_name as name")
        .from("my_entity")
        .where("status = ?", "active"),
    MySummary.class
);
```

## SqlQuery DSL Reference

```java
new SqlQuery()
    .select("SELECT col1, col2")        // or .selectColumns("col1", "col2")
    .selectDistinct("category")          // SELECT DISTINCT
    .from("table_name t")
    .join("INNER JOIN other o ON (t.id = o.t_id)")
    .scope("tenant_id = ?", tenantId)    // mandatory filter, ANDed around everything below
    .where("col = ?", value)             // col = ?; a fragment containing OR is parenthesized
    .andWhere("other > ?", val2)         // AND other > ?
    .orWhere("flag = ?", true)           // OR flag = ?
    .whereIn("id", ids)                  // WHERE id IN (?, ...); empty -> 1 = 0
    .andWhereIn("status", statuses)      // AND status IN (?, ...); empty -> 1 = 0
    .orWhereIn("code", codes)            // OR code IN (?, ...); empty -> 1 = 0
    .conditionIn("region", regions)      // WHERE or AND region IN (?, ...); for dynamic builders
    .condition("amount BETWEEN ? AND ?", low, high)
    .groupBy("category")                 // GROUP BY category
    .having("COUNT(*) > ?", 1)           // HAVING COUNT(*) > ?
    .orderBy("col", Direction.DESC)      // ORDER BY col desc
    .orderBy("col2", Direction.ASC)      // Multiple: ORDER BY col desc, col2 asc
    .orderBy("CASE WHEN x=1 THEN 0 END") // Raw expression (allowlist dynamic inputs!)
    .limit(10)
    .offset(20)
    .paginate(pageSize, offset);         // Convenience for limit + offset

// Branching a mutable SqlQuery safely
SqlQuery copy = filter.copy();           // Independent copy of all clauses
SqlQuery unpaged = paged.withoutPaging();// Clears LIMIT and OFFSET, keeps ORDER BY
SqlQuery countable = paged.forCount();   // Clears ORDER BY, LIMIT, and OFFSET for count()

// Explicit raw factories (preferred over legacy SqlQuery.raw)
SqlQuery.fragment("WHERE status = ?", "active");
SqlQuery.statement("SELECT * FROM t1 INNER JOIN t2 ON ... WHERE x > ?", value);
```

`SqlQuery` instances are mutable — use `copy()` (or `withoutPaging()` / `forCount()`) before branching.
`queryPage` and `querySlice` add `LIMIT`/`OFFSET` themselves, to raw SQL too: never write your own.
Use `COUNT(*) OVER() AS total_count` only for grouped pages; it is slow on large ungrouped results.
Entity operations (`queryEntity`, `queryOne`, `queryPage`, `querySlice`, `count`) accept **fragments** only.
`count(...)` rejects sorting and paging (call `query.forCount()`) and grouping (write a statement).
Custom-row and projection operations (`query`, `queryRows`, `queryRow`, `queryProjection`,
`queryProjectionOne`, `JdbcQueries.queryPage`, `JdbcQueries.querySlice`) accept **complete statements** only.

## Projection Reads

Projection helpers map Java `record`s and immutable Kotlin data classes once-per-query with the same
naming and conversion rules as Spring's `DataClassRowMapper` (without its per-row exception overhead),
fall back to `DataClassRowMapper` for mutable beans, and use `SingleColumnRowMapper` for simple
types (`String`, `Long`, `BigDecimal`, dates, enums). Aliases must match constructor parameter or
bean property names.

```java
record MySummary(Long id, String name) {}

Optional<MySummary> summary = repository.queryProjectionOne(
    SqlQuery.statement(
        "SELECT id AS id, display_name AS name FROM my_entity WHERE id = ?",
        1L
    ),
    MySummary.class
);
```

For custom conversions, use `queryRow(...)` / `queryRows(...)` with a Spring `RowMapper<T>`.

## Custom Mappers (Spring `RowMapper<T>` for JOINs)

### Simple JOIN Mapper
```java
public class ProposalMapper implements RowMapper<Proposal> {
    private final Map<Key, Contractor> contractors = new LinkedHashMap<>();

    @Override
    public Proposal mapRow(ResultSet rs, int rowNum) throws SQLException {
        var p = new Proposal();
        p.setRefs(Key.of("pr_key", rs.getLong("pr_key")));
        p.setDistance(rs.getInt("dist"));
        if (rs.getObject("sc_key") != null) {
            long scKey = rs.getLong("sc_key");
            String name = rs.getString("sc_name");
            var contractor = contractors.computeIfAbsent(
                Key.of("sc_key", scKey),
                k -> {
                    var c = new Contractor("sc_key", scKey);
                    c.setName(name);
                    return c;
                });
            p.setContractor(contractor);
        }
        return p;
    }
}

var mapper = new ProposalMapper();
List<Proposal> results = repository.query(
    SqlQuery.statement("SELECT * FROM proposal p INNER JOIN contractor c ON (c.sc_key = p.sc_key)"),
    mapper
);
```

### Many-to-Many Mapper (using `mapRowUnchecked` inside `computeIfAbsent`)
```java
public class ProposalTaskMapper implements RowMapper<ProposalTask> {
    private final Map<Key, Proposal> proposals = new LinkedHashMap<>();
    private final Map<Key, Task> tasks = new LinkedHashMap<>();

    @Override
    public ProposalTask mapRow(ResultSet rs, int rowNum) throws SQLException {
        var pt = PersistableRowMapper.of(ProposalTask.class).mapRow(rs, rowNum);
        if (rs.getObject("pr_key") != null) {
            var prop = proposals.computeIfAbsent(
                Key.of("pr_key", rs.getLong("pr_key")),
                k -> PersistableRowMapper.of(Proposal.class).mapRowUnchecked(rs, rowNum));
            pt.setProposal(prop);
            prop.addTask(pt);
        }
        if (rs.getObject("t_key") != null) {
            var task = tasks.computeIfAbsent(
                Key.of("t_key", rs.getLong("t_key")),
                k -> PersistableRowMapper.of(Task.class).mapRowUnchecked(rs, rowNum));
            pt.setTask(task);
        }
        return pt;
    }

    public List<Proposal> getProposals() { return new ArrayList<>(proposals.values()); }
}
```

`mapRowUnchecked(ResultSet, int)` wraps `SQLException` in Spring's `UncategorizedSQLException`,
keeping errors inside Spring's `DataAccessException` hierarchy while compiling inside standard Java
`Function` lambdas.

### Lambda Mapper (with real `ResultSet`)
```java
List<Proposal> results = repository.query(
    SqlQuery.statement("SELECT * FROM est_proposal"),
    (rs, row) -> {
        var e = new Proposal();
        e.setPr_key(rs.getLong("pr_key"));
        e.setDistance(rs.getInt("dist"));
        e.setSubmitDeadline(rs.getObject("submit_deadline", LocalDate.class));
        return e;
    }
);
```

## Explicit Relation Loading

Collections are not auto-loaded. Compose relationships explicitly after the base query using
`whereIn` (empty ID lists safely render `1 = 0`):

```java
RelationLoader.attachOneToMany(
    orders,
    ids -> lineItemRepository.queryEntity(
        new SqlQuery().whereIn("order_id", ids),
        LineItem.class
    ),
    Order::getId,
    item -> item.getOrder().getId(), // LineItem: @Ref @Named("order_id") Order order
    Order::setItems
);
```

Chunk large ID lists according to the target database's parameter limit.
Prefer this explicit pattern over hidden lazy loading.

## Operational Boundaries

- Spring JDBC is a published API dependency because its types (`JdbcTemplate`, `RowMapper`,
  `DataAccessException`) are exposed by repository contracts.
- `insertAll`, `updateAll`, and `deleteAll` use JDBC batching and return unchecked affected counts.
  A stale `@Version` throws; versioned rows are batched on MariaDB and PostgreSQL.
- `save`, `updateFields`, and `delete` throw unless exactly one row is affected.
- `saveAll` executes one save per entity to preserve generated-key behavior. That is one network
  round trip per entity, so prefer `insertAll`/`updateAll`, and never call `save` or `get` in a loop.
- Repository and relation helpers do not start transactions. Callers control transaction boundaries.

## Schema Validation

Use `SchemaValidator` in tests or startup validation to catch drift between entity mappings and the
real schema:

```java
SchemaValidator.assertMappings(
    dataSource,
    MyEntity.class,
    OtherEntity.class
);
```

It checks:
- Table or view existence in the connection's current schema (qualify `@Named("schema.table")` for
  others)
- Required columns derived from getters and annotations
- Declared primary-key columns and order against database metadata
- Missing setters for actionable mapped fields
- Common `@Ref` / `RefValue` / `@Version` configuration mistakes
- Two properties writing the same column
- Collection fields are ignored by convention

## Key Class
```java
Key.of("column_name", 123L)              // Single key
Key.of("external_id", UUID.randomUUID()) // UUID key
Key.of("code", "customer-one")           // String key
Key.of("col1", 1L).add("col2", 2L)       // Composite key
key.primaryKey()                         // Get Pair<String,Long>
key.primary()                            // Type-neutral Pair<String,Object>
key.value("external_id", UUID.class)     // Typed value access
key.count()                              // Number of key parts
Key.None                                 // Immutable empty-key sentinel
```

## Common Patterns

### Foreign Key Reference (Entity)
```java
// Schema: proposal.sc_key → contractor.sc_key
@PrimaryKey("pr_key")
public class Proposal extends Model {
    @Ref private Contractor contractor; // Column sc_key, because Contractor's PK is sc_key
}

// Schema: orders.customer_id → customers.id; both primary keys are named id
@Named("orders")
@PrimaryKey("id")
public class Order extends Model {
    @Ref @Named("customer_id") private Customer customer;
}

proposal.setContractor(new Contractor("sc_key", 1L));
repository.save(proposal); // INSERT includes sc_key=1
```

### Foreign Key with Label (`RefValue`)
```java
// Sole mapping of supplier_id; no separate scalar supplierId is needed.
@Ref(value = "supplier_id", label = "sup_name")
private RefValue supplierRef;
```

`RefValue` is a first-class FK value, not a loaded related entity:
- `@Ref.value` is the sole persistence column. Insert/update bind `referenceValue()` (the FK),
  never `getValue()` (the display label). Prefer `RefValue.ofId(id)` / `RefValue.ofId(id, label)`
  so callers do not repeat the SQL column name, and `asLong()` / `asUuid()` / `asString()` to read
  the FK back cleanly.
- Generated base-table reads select the FK only. A non-null FK produces a usable `RefValue` even
  without the label column; `getValue()` is then null. An explicit joined query mapped with
  `PersistableRowMapper` can supply the configured label column/alias. A SQL NULL FK maps to a null
  property.
- `@Ref.value` must be nonblank for row mapping; `@Ref.label` is optional and skipped when blank.
  `SchemaValidator` enforces the same rule, rejecting any `@Ref` on `RefValue` with a blank `value`.
- A null reference (or a reference with no FK value) writes SQL NULL when that property is included
  in the write; the database still enforces nullability.
- Labels never trigger joins, cascades, or writes to the referenced table. Saving an unchanged
  entity still issues an UPDATE, not a dirty-checked no-op; a missing or changed label does not
  change the persisted FK.

Do not also map a writable scalar property to the same FK column; `SchemaValidator` rejects it.

Verification anchors: `ReferenceCrudTest` covers reference-only insert, base and joined reads, and
clearing nullable FKs; `PersistableRowMapperTest` and `PersistableRowMapperLabelTest` cover label
mapping.

### Composite Primary Key (Junction Table)
```java
@PrimaryKey("t_key")
@PrimaryKey("pr_key")
public class ProposalTask extends Model {
    @Ref private Proposal proposal;
    @Ref private Task task;
}
// Insert derives and returns Key { t_key, pr_key } from the mapped references.
// All repository predicates use both key parts.
```

### New vs Existing Entity
```java
entity.isNew() // true if getRefs() is null or empty
// save() calls INSERT if isNew(), UPDATE otherwise
```

For assigned inserts, set the insertable mapped key property, leaving refs empty.
Insert-excluded key properties never supply assigned or fallback insertion identity.
`setIdentifier`/`setRefs` makes `save` choose UPDATE, even for a row not yet inserted.
`updateFields` always updates and rejects empty/invalid/duplicate selections, keys,
skipped/collection/non-updatable properties, and incomplete identity before JDBC.
All generated write paths honor `@Write`; no-eligible-column operations fail.
No read-before-write or automatic refresh occurs. Independent narrow entities can map fixed table
slices; subclasses still inherit all mapped properties.
Consumers own authorization, tenancy, concurrency and transactions.
See [partial writes](docs/partial-writes.md) for semantics and verification.

## JSON / REST API Boundary Convention

Default behavior is intentionally untouched and has **no** runtime JSON library dependency.
- For new API endpoints, returning Java `record`s or Kotlin (`@Serializable`) `data class`es via
  `queryProjection(...)` / `JdbcQueries` works cleanly with Jackson 2, Jackson 3, and
  `kotlinx.serialization` with zero annotations.
- If an app round-trips `Model` / `Persistable` entities through Jackson directly, opt in with the
  provided zero-runtime-dependency mix-ins (`org.viablespark.persistence.jackson`):

```java
// Jackson 2 (Spring Boot 3):
objectMapper
    .addMixIn(Persistable.class, PersistableJsonMixIn.class)
    .addMixIn(Key.class, KeyJsonMixIn.class)
    .addMixIn(RefValue.class, RefValueJsonMixIn.class);

// Jackson 3 (Spring Boot 4):
JsonMapper.builder()
    .addMixIn(Persistable.class, PersistableJsonMixIn.class)
    .addMixIn(Key.class, KeyJsonMixIn.class)
    .addMixIn(RefValue.class, RefValueJsonMixIn.class)
    .build();
```

`PersistableJsonMixIn` keeps `refs` intact for `save()` round-trips while hiding derived `isNew()`,
`identifier`, and `id` (which throws for UUID/String keys — note that subclasses overriding
`getId()` with their own domain field will also have `id` hidden if registered on
`Persistable.class`). `KeyJsonMixIn` and `RefValueJsonMixIn` bind `"keys"` / `"ref"` to
type-neutral `parts()` / `setParts(...)` and `reference()` / `setReference(...)` so String, UUID
(deserialized as `String`), integral, and composite keys round-trip without
`MismatchedInputException`.

## Error Handling
```java
try {
    repository.save(entity);
} catch (DataAccessException e) {
    // Spring's exception taxonomy is preserved for database failures,
    // including UncategorizedSQLException from PersistableRowMapper.mapRowUnchecked.
    // OptimisticLockingFailureException (stale @Version) is one of these: reload or return 409.
}
```

These are not `DataAccessException`s: `IllegalArgumentException` for an invalid mapping, key, or
selection, and `IllegalStateException` when an unversioned `save`, `updateFields`, or `delete` does
not affect exactly one row.

Single-result helpers throw `IllegalStateException` when more than one row matches:

```java
Optional<MyEntity> one = repository.queryOne(query, MyEntity.class);
Optional<MySummary> projection = repository.queryProjectionOne(query, MySummary.class);
Optional<String> scalar = repository.queryRow(query, rowMapper);
```

## Testing Setup
```java
@BeforeEach
void setUp() {
    db = new EmbeddedDatabaseBuilder()
        .addDefaultScripts() // loads schema.sql, data.sql from classpath
        .setName("TestDB")
        .build();
    repository = new MyRepository(new JdbcTemplate(db));
}

@AfterEach
void tearDown() { db.shutdown(); }
```
