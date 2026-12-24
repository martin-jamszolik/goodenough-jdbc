# goodenough-jdbc (1.8.x / Java 11, 4.x API parity) — LLM Agent Instructions

## Overview
Lightweight schema-first JDBC library built **on top of** `spring-jdbc` (Java 11 / Spring Framework 5.3 on `1.x-java-11`, full API parity with `4.x`).
It maps annotated entities to existing tables and provides repository CRUD, partial writes (`@Write`,
`updateFields`), a positional query DSL (`SqlQuery` including `whereIn`), DTO projections,
Spring `RowMapper<T>` integration over real `ResultSet`s, explicit relation loaders, and
`SchemaValidator`.

## Mandatory Decision Rule (read before writing any SQL)

`goodenough-jdbc` wraps `spring-jdbc`. Do **not** treat `JdbcTemplate` as the default API just
because `protected final JdbcTemplate jdbc` is in scope. Follow this routing table for all new code:

| Task | Use (`goodenough-jdbc`) | Do NOT use |
| --- | --- | --- |
| Single-table INSERT / UPDATE / DELETE | `save()`, `updateFields()`, `delete()` | `jdbc.update(...)` |
| Batch single-table writes | `insertAll()`, `updateAll()`, `deleteAll()` | `jdbc.batchUpdate(...)` |
| Single-table read by PK | `repository.get(Key.of(...), Entity.class)` | `jdbc.queryForObject(...)` |
| Single-table filtered read / count | `queryEntity(SqlQuery.fragment(...), ...)`, `queryOne(...)`, `count(...)` | `jdbc.query(...)` |
| Dynamic `IN (...)` filter | `new SqlQuery().whereIn("col", ids)` / `andWhereIn` / `orWhereIn` / `conditionIn` | Hand-built `"?,?,?"` strings |
| DTO / Kotlin `data class` read (including JOINs) | `queryProjection(SqlQuery.statement(...), Dto.class)` / `queryProjectionOne(...)` | `jdbc.query(sql, (rs, i) -> new Dto(...))` |
| Custom multi-table `ResultSet` mapping | `query(SqlQuery.statement(...), rowMapper)` / `queryRows(...)` / `queryRow(...)` | `jdbc.query(sql, rowMapper)` |
| Read-only / cross-table / reporting repository (no primary entity) | Extend or inject `JdbcQueries` (`queryProjection`, `queryRows`, `queryRow`) | Dummy `BaseRepository<FakeEntity>` or raw `JdbcTemplate` |
| Mapping an entity inside `computeIfAbsent` / Java `Function` | `PersistableRowMapper.of(E.class).mapRowUnchecked(rs, rowNum)` | `SqlRowSet` or `try/catch` boilerplate |
| Loading child collections for parent rows | `RelationLoader.attachOneToMany(...)` | N+1 loops or manual grouping |
| Verifying entity mappings against schema | `SchemaValidator.assertMappings(dataSource, ...)` | Manual column-name assertions |

### Allowed direct `JdbcTemplate` (`jdbc`) escape hatches
Drop down to `jdbc` directly **only** when a query genuinely needs something `BaseRepository`
cannot express:
1. Optimistic locking / conditional writes (`UPDATE ... WHERE pk = ? AND revision = ?` where an
   affected-row count of `0` must be handled instead of throwing `IllegalStateException`).
2. Locking reads (`SELECT ... FOR UPDATE`), DDL, or driver-specific calls.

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

### Common 1.7.x → 1.8.0 (4.x parity) confusions
- `PersistableMapper<T>` and `SqlRowSet` wrapping were **removed in 1.8.0** (matching `4.0` on `main`). Use Spring's standard
  `org.springframework.jdbc.core.RowMapper<T>` directly over `java.sql.ResultSet` (including
  `rs.getObject("col", LocalDate.class)`, `LocalDateTime.class`, `UUID.class`, etc.).
- `SqlQuery.raw(...)` is **legacy** — never emit it in new code. Use `SqlQuery.fragment(...)` for
  entity methods and `SqlQuery.statement(...)` for projections/custom `RowMapper` methods.
- Do **not** instantiate `DataClassRowMapper` or `GeneratedKeyHolder` manually — `queryProjection`
  and `save()` already manage them.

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

    @Ref                 // Foreign key: auto-maps by convention (entity's PK)
    private OtherEntity other;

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
- `@Ref` on `Persistable` type = foreign key reference (stores only the key).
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
Optional<MyEntity> found = repository.get(Key.of("pk_column", 1L), MyEntity.class);

// UPDATE - automatic when entity has refs set
found.get().setName("Updated");
repository.save(found.get()); // updates because isNew() == false

// Selected UPDATE: complete refs required; Java/Kotlin property names, not column names.
repository.updateFields(found.get(), "name", "other");
// Selected null writes NULL; unselected values are untouched and need not be loaded.

// DELETE
repository.delete(entity); // uses entity.getRefs()
```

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
        .where("status = ?", "active")
        .andWhereIn("region", List.of("east", "west"))
        .orWhere("priority = ?", "high")
        .orderBy("created_date", SqlQuery.Direction.DESC)
        .paginate(20, 40), // limit 20, offset 40
    MyEntity.class
);

// Single-result entity read
Optional<MyEntity> one = repository.queryOne(
    new SqlQuery().where("id = ?", 1L),
    MyEntity.class
);

// Ad-hoc scalar / DTO reads (complete SQL statements only)
Optional<String> status = repository.queryRow(
    new SqlQuery()
        .selectColumns("status")
        .from("my_entity")
        .where("id = ?", 1L),
    (rs, rowNum) -> rs.getString("status")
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
    .where("col = ?", value)             // WHERE col = ?
    .andWhere("other > ?", val2)         // AND other > ?
    .orWhere("flag = ?", true)           // OR flag = ?
    .whereIn("id", ids)                  // WHERE id IN (?, ...); empty -> 1 = 0
    .andWhereIn("status", statuses)      // AND status IN (?, ...); empty -> 1 = 0
    .orWhereIn("code", codes)            // OR code IN (?, ...); empty -> 1 = 0
    .conditionIn("region", regions)      // WHERE or AND region IN (?, ...); for dynamic builders
    .condition("amount BETWEEN ? AND ?", low, high)
    .orderBy("col", Direction.DESC)      // ORDER BY col desc
    .orderBy("col2", Direction.ASC)      // Multiple: ORDER BY col desc, col2 asc
    .orderBy("CASE WHEN x=1 THEN 0 END") // Raw expression (allowlist dynamic inputs!)
    .limit(10)
    .offset(20)
    .paginate(pageSize, offset);         // Convenience for limit + offset

// Explicit raw factories (preferred over legacy SqlQuery.raw)
SqlQuery.fragment("WHERE status = ?", "active");
SqlQuery.statement("SELECT * FROM t1 INNER JOIN t2 ON ... WHERE x > ?", value);
```

`SqlQuery` instances are mutable — do not reuse one instance across multiple repository calls.
Entity operations (`queryEntity`, `queryOne`, `count`) accept **fragments** only.
Custom-row and projection operations (`query`, `queryRows`, `queryRow`, `queryProjection`,
`queryProjectionOne`) accept **complete statements** only.

## Projection Reads

Projection helpers use Spring 5.3's `DataClassRowMapper`, so aliases must match constructor
parameter names or bean property names. (On Java 11, use a constructor-based class or Kotlin
`data class`; Java `record`s require Java 16+.)

```java
public final class MySummary {
    private final Long id;
    private final String name;

    public MySummary(Long id, String name) {
        this.id = id;
        this.name = name;
    }

    public Long getId() { return id; }
    public String getName() { return name; }
}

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
    item -> item.getOrder().getId(),
    Order::setItems
);
```

Chunk large ID lists according to the target database's parameter limit.
Prefer this explicit pattern over hidden lazy loading.

## Operational Boundaries

- Spring JDBC is a published API dependency because its types (`JdbcTemplate`, `RowMapper`,
  `DataAccessException`) are exposed by repository contracts.
- `insertAll`, `updateAll`, and `deleteAll` use JDBC batching.
- `saveAll` executes one save per entity to preserve generated-key behavior.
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
- Table existence
- Required columns derived from getters and annotations
- Declared primary-key columns and order against database metadata
- Missing setters for actionable mapped fields
- Common `@Ref` / `RefValue` configuration mistakes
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
    @Ref private Contractor contractor; // Stores only the FK value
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

Do not also map a writable scalar property to the same FK column. `SchemaValidator` does not
currently reject duplicate-column mappings; keep one authoritative mapped property.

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
- For new API endpoints, returning immutable DTO classes or Kotlin (`@Serializable`) `data class`es
  via `queryProjection(...)` / `JdbcQueries` works cleanly with Jackson and `kotlinx.serialization`
  with zero annotations.
- If an app round-trips `Model` / `Persistable` entities through Jackson directly, opt in with the
  provided zero-runtime-dependency mix-ins (`org.viablespark.persistence.jackson`):

```java
// Jackson 2 (Spring 5.3 / Spring Boot 2.x):
objectMapper
    .addMixIn(Persistable.class, PersistableJsonMixIn.class)
    .addMixIn(Key.class, KeyJsonMixIn.class)
    .addMixIn(RefValue.class, RefValueJsonMixIn.class);
```

*(The same `jackson-annotations` contract also works with Jackson 3 on `main` / Java 17+.)*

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
}
```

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
