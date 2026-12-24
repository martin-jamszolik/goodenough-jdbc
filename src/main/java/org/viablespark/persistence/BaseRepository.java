/*
 * Copyright (c) 2023 the original author or authors.
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and limitations under the License.
 */

package org.viablespark.persistence;

import java.lang.reflect.Modifier;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.GenericTypeResolver;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.viablespark.persistence.dsl.SqlClause;
import org.viablespark.persistence.dsl.SqlQuery;
import org.viablespark.persistence.dsl.WithSql;
import org.viablespark.persistence.validation.SqlQueryValidator;

public abstract class BaseRepository<E extends Persistable> extends JdbcQueries {

  private static final Logger log = LoggerFactory.getLogger(BaseRepository.class);
  private static final String WINDOW_TOTAL_COUNT_ALIAS = "_ge_total_count";

  private final Class<E> entityType;
  private volatile Boolean windowCountSupported;

  /** Resolves the entity type from the subclass declaration, for example {@code {}} or a DAO. */
  @SuppressWarnings({"exports", "unchecked"})
  public BaseRepository(JdbcTemplate db) {
    super(db);
    Class<?> declared = GenericTypeResolver.resolveTypeArgument(getClass(), BaseRepository.class);
    this.entityType =
        declared == null || Modifier.isAbstract(declared.getModifiers())
            ? null
            : (Class<E>) declared;
  }

  /** Names the entity type explicitly, for repositories that are generic themselves. */
  @SuppressWarnings("exports")
  public BaseRepository(JdbcTemplate db, Class<E> entityType) {
    super(db);
    this.entityType = Objects.requireNonNull(entityType, "Entity type must not be null");
  }

  private Class<E> entityType() {
    if (entityType == null) {
      throw new IllegalStateException(
          getClass().getName()
              + " does not declare a concrete entity type; pass it to the BaseRepository"
              + " constructor or use the method that accepts a Class");
    }
    return entityType;
  }

  public Optional<Key> save(E entity) {
    try {
      if (entity.isNew()) {
        return insertEntity(entity);
      } else {
        return updateEntity(entity);
      }
    } catch (IllegalArgumentException | IllegalStateException e) {
      log.error("Rejected save of entity {}", describeEntity(entity), e);
      throw e;
    } catch (DataAccessException e) {
      log.error("Failed to save entity {}", describeEntity(entity), e);
      throw e;
    } catch (Exception e) {
      String description = describeEntity(entity);
      log.error("Failed to save entity {}", description, e);
      throw new RuntimeException("Failed to save entity: " + description, e);
    }
  }

  private Optional<Key> insertEntity(E entity) throws Exception {
    SqlClause insertClause = WithSql.getInsertClause(entity);
    String sql =
        String.format(
            "INSERT INTO %s %s", deriveEntityName(entity.getClass()), insertClause.clause());
    if (log.isDebugEnabled()) {
      log.debug(
          "Executing insert for {} with SQL [{}] and values {}",
          entity.getClass().getSimpleName(),
          sql,
          Arrays.toString(insertClause.values()));
    }
    List<String> primaryKeys = WithSql.getPrimaryKeys(entity.getClass());
    Key assignedKey = WithSql.getEntityKey(entity);
    Key insertedKey;
    if (!primaryKeys.isEmpty() && assignedKey.count() == primaryKeys.size()) {
      int inserted = update(sql, insertClause.values());
      requireSingleAffectedRow("insert", entity, inserted);
      insertedKey = assignedKey;
    } else {
      KeyHolder keyHolder = execWithKey(sql, insertClause.values());
      insertedKey = resolveInsertedKey(entity, keyHolder);
    }
    if (insertedKey.count() > 0) {
      entity.setRefs(insertedKey);
    }
    WithSql.applyInsertedState(entity, insertedKey);

    return optionalIdentity(entity);
  }

  private Optional<Key> updateEntity(E entity) throws Exception {
    WithSql.validateKey(entity.getClass(), entity.getRefs());
    return executeUpdate(entity, WithSql.getUpdateClause(entity));
  }

  /**
   * Updates only the selected mapped Java properties. Requires complete identity; selected nulls
   * write SQL NULL. Callers own authorization, concurrency policy, and transaction boundaries.
   */
  public Optional<Key> updateFields(E entity, String... properties) {
    WithSql.validateKey(entity.getClass(), entity.getRefs());
    try {
      return executeUpdate(entity, WithSql.getUpdateClause(entity, properties));
    } catch (SQLException ex) {
      throw new RuntimeException("Failed to update entity: " + describeEntity(entity), ex);
    }
  }

  private Optional<Key> executeUpdate(E entity, SqlClause updateClause) {
    String sql =
        String.format("UPDATE %s %s", deriveEntityName(entity.getClass()), updateClause.clause());
    if (log.isDebugEnabled()) {
      log.debug(
          "Executing update for {} with SQL [{}] and values {}",
          entity.getClass().getSimpleName(),
          sql,
          Arrays.toString(updateClause.values()));
    }
    int updated = update(sql, updateClause.values());
    requireSingleAffectedRow("update", entity, updated);
    WithSql.incrementVersion(entity);

    return Optional.ofNullable(entity.getRefs());
  }

  public void delete(E entity) {
    WithSql.validateKey(entity.getClass(), entity.getRefs());
    SqlClause predicate = deletePredicate(entity);
    String sql =
        String.format(
            "DELETE FROM %s WHERE %s", deriveEntityName(entity.getClass()), predicate.clause());
    if (log.isDebugEnabled()) {
      log.debug("Deleting entity {} using SQL [{}]", describeEntity(entity), sql);
    }
    int deleted = update(sql, predicate.values());
    requireSingleAffectedRow("delete", entity, deleted);
  }

  /** Fetches by single-column primary key; use {@link #get(Key)} for composite keys. */
  public Optional<E> findById(Object id) {
    return get(singleKey(id));
  }

  /**
   * Deletes by single-column primary key and reports whether a row existed. This is unconditional:
   * use {@link #delete} when a {@link org.viablespark.persistence.dsl.Version} must be checked.
   */
  public boolean deleteById(Object id) {
    SqlClause predicate = keyPredicate(singleKey(id));
    String sql =
        String.format(
            "DELETE FROM %s WHERE %s", deriveEntityName(entityType()), predicate.clause());
    return update(sql, predicate.values()) > 0;
  }

  private Key singleKey(Object id) {
    Objects.requireNonNull(id, "Identifier must not be null");
    List<String> primaryKeys = WithSql.getPrimaryKeys(entityType());
    if (primaryKeys.size() != 1) {
      throw new IllegalArgumentException(
          entityType().getName() + " needs one @PrimaryKey column but declares " + primaryKeys);
    }
    return Key.of(primaryKeys.get(0), id);
  }

  /**
   * Updates every row matching a {@code WHERE} fragment and returns the affected count. Values are
   * keyed by Java property name; references and enums are converted, and a mapped {@link
   * org.viablespark.persistence.dsl.Version} is incremented. An unfiltered query is rejected.
   */
  public int updateWhere(Map<String, ?> values, SqlQuery where) {
    requireFilter(where, "updateWhere");
    SqlClause set = WithSql.getSetClause(entityType(), values);
    String sql =
        String.format("UPDATE %s %s %s", deriveEntityName(entityType()), set.clause(), where.sql());
    Object[] arguments =
        Stream.concat(Arrays.stream(set.values()), Arrays.stream(where.values())).toArray();
    return update(sql, arguments);
  }

  /**
   * Deletes every row matching a {@code WHERE} fragment and returns the affected count. An
   * unfiltered query is rejected.
   */
  public int deleteWhere(SqlQuery where) {
    requireFilter(where, "deleteWhere");
    return update(
        String.format("DELETE FROM %s %s", deriveEntityName(entityType()), where.sql()),
        where.values());
  }

  /**
   * Executes a complete {@code INSERT}, {@code UPDATE}, or {@code DELETE} statement, such as an
   * upsert, and returns the affected count. The SQL runs exactly as written.
   */
  public int executeUpdate(SqlQuery statement) {
    requireStatement(statement, "executeUpdate");
    SqlQueryValidator.assertPlaceholderCount(statement);
    return update(statement.sql(), statement.values());
  }

  private void requireFilter(SqlQuery query, String method) {
    requireFragment(query, method);
    SqlQueryValidator.assertPlaceholderCount(query);
    if (!query.isFiltered()) {
      throw new IllegalArgumentException(
          method + " requires a WHERE condition; use executeUpdate to affect every row");
    }
    if (query.hasSelectOnlyClauses()) {
      throw new IllegalArgumentException(
          method + " supports no join, grouping, or offset; use executeUpdate for custom SQL");
    }
  }

  public Optional<E> get(Key key) {
    return get(key, entityType());
  }

  public Optional<E> get(Key key, Class<E> cls) {
    WithSql.validateKey(cls, key);
    SqlClause predicate = keyPredicate(key);
    String sql = selectFrom(cls, keyNames(key)) + " WHERE " + predicate.clause();
    if (log.isDebugEnabled()) {
      log.debug("Fetching {} using SQL [{}] and key {}", cls.getSimpleName(), sql, key);
    }
    List<E> list;
    try {
      list = queryRows(sql, predicate.values(), PersistableRowMapper.of(cls));
    } catch (RuntimeException ex) {
      log.error(
          "Failed to execute get for {} with SQL [{}] and key {}", cls.getName(), sql, key, ex);
      throw ex;
    }

    return list.stream()
        .findFirst()
        .map(
            entity -> {
              if (WithSql.getPrimaryKeys(cls).isEmpty()) {
                entity.setRefs(key);
              }
              return entity;
            });
  }

  public List<E> queryEntity(SqlQuery query) {
    return queryEntity(query, entityType());
  }

  public List<E> queryEntity(SqlQuery query, Class<E> cls) {
    requireFragment(query, "queryEntity");
    List<String> primaryKeyNames = primaryKeyNames(cls, query);
    SqlQueryValidator.assertPlaceholderCount(query);
    String sql = selectFrom(cls, primaryKeyNames) + " " + query.sql();
    if (log.isDebugEnabled()) {
      log.debug(
          "Executing queryEntity for {} with SQL [{}] and values {}",
          cls.getSimpleName(),
          sql,
          Arrays.toString(query.values()));
    }
    try {
      return queryRows(sql, query.values(), PersistableRowMapper.of(cls));
    } catch (RuntimeException ex) {
      log.error(
          "Failed to execute queryEntity for {} with SQL [{}] and values {}",
          cls.getName(),
          sql,
          Arrays.toString(query.values()),
          ex);
      throw ex;
    }
  }

  public List<E> query(SqlQuery query, RowMapper<E> mapper) {
    requireStatement(query, "query");
    SqlQueryValidator.assertPlaceholderCount(query);
    if (log.isDebugEnabled()) {
      log.debug(
          "Executing custom query with SQL [{}] and values {}",
          query.sql(),
          Arrays.toString(query.values()));
    }
    return queryRows(query.sql(), query.values(), mapper);
  }

  public Optional<E> queryOne(SqlQuery query) {
    return queryOne(query, entityType());
  }

  public Optional<E> queryOne(SqlQuery query, Class<E> cls) {
    requireFragment(query, "queryOne");
    List<String> primaryKeyNames = primaryKeyNames(cls, query);
    SqlQueryValidator.assertPlaceholderCount(query);
    String sql = selectFrom(cls, primaryKeyNames) + " " + query.sql();
    return singleResult(queryAtMostTwo(sql, PersistableRowMapper.of(cls), query.values()), sql);
  }

  /**
   * Fetches a page of entities with the total matching row count. On databases that support {@code
   * COUNT(*) OVER()} (MariaDB 10.2+, PostgreSQL, MySQL 8+, SQL Server, Oracle, SQLite, H2), this
   * runs in a single round trip, falling back to {@link #count} only when an out-of-range {@code
   * offset} returns zero rows. On other databases (such as HSQLDB), it skips the count query when
   * the page itself reveals the total.
   */
  public Page<E> queryPage(SqlQuery query, int limit, int offset) {
    return queryPage(query, limit, offset, entityType());
  }

  public Page<E> queryPage(SqlQuery query, int limit, int offset, Class<E> cls) {
    requireFragment(query, "queryPage");
    requirePositiveLimit(limit);
    requireNonNegativeOffset(offset);
    if (query.isRaw()) {
      throw new IllegalArgumentException(
          "queryPage requires a composed SqlQuery fragment; use new SqlQuery()...");
    }
    if (query.hasPaging()) {
      throw new IllegalArgumentException(
          "queryPage sets its own limit and offset; omit limit/offset/paginate on the SqlQuery");
    }
    if (query.hasGrouping()) {
      throw new IllegalArgumentException(
          "queryPage on an entity repository does not support groupBy or having; "
              + "use JdbcQueries.queryPage for grouped projections");
    }
    SqlQueryValidator.assertPlaceholderCount(query);
    SqlQuery paged = query.copy().paginate(limit, offset);
    List<String> primaryKeyNames = primaryKeyNames(cls, paged);
    if (supportsWindowCount()) {
      String sql =
          "SELECT "
              + selectClause(cls, primaryKeyNames)
              + ", COUNT(*) OVER() AS "
              + WINDOW_TOTAL_COUNT_ALIAS
              + " FROM "
              + deriveEntityName(cls)
              + " "
              + paged.sql();
      Page<E> page =
          queryPage(
              sql,
              paged.values(),
              PersistableRowMapper.of(cls),
              WINDOW_TOTAL_COUNT_ALIAS,
              limit,
              offset);
      if (page.isEmpty() && offset > 0) {
        return new Page<>(page.items(), count(query.forCount(), cls), limit, offset);
      }
      return page;
    }
    String sql = selectFrom(cls, primaryKeyNames) + " " + paged.sql();
    List<E> items = queryRows(sql, paged.values(), PersistableRowMapper.of(cls));
    long totalCount =
        items.size() < limit && (offset == 0 || !items.isEmpty())
            ? (long) offset + items.size()
            : count(query.forCount(), cls);
    return new Page<>(items, totalCount, limit, offset);
  }

  /**
   * Fetches up to {@code limit} entities plus a {@code hasNext} flag in a single round trip without
   * computing a total row count. Works with both {@code offset} and keyset filters.
   */
  public Slice<E> querySlice(SqlQuery query, int limit) {
    return querySlice(query, limit, entityType());
  }

  public Slice<E> querySlice(SqlQuery query, int limit, Class<E> cls) {
    requireFragment(query, "querySlice");
    requirePositiveLimit(limit);
    SqlQueryValidator.assertPlaceholderCount(query);
    SqlQuery effective = query;
    if (!query.isRaw()) {
      if (query.getLimit() != null) {
        throw new IllegalArgumentException(
            "querySlice sets its own limit; omit limit/paginate on the SqlQuery");
      }
      effective = query.copy().limit(limit + 1);
    }
    List<String> primaryKeyNames = primaryKeyNames(cls, effective);
    String sql = selectFrom(cls, primaryKeyNames) + " " + effective.sql();
    return querySlice(sql, effective.values(), PersistableRowMapper.of(cls), limit);
  }

  public boolean exists(Key key) {
    return exists(key, entityType());
  }

  public boolean exists(Key key, Class<E> cls) {
    WithSql.validateKey(cls, key);
    SqlClause predicate = keyPredicate(key);
    String sql = "SELECT 1 FROM " + deriveEntityName(cls) + " WHERE " + predicate.clause();
    ResultSetExtractor<Boolean> anyRow = ResultSet::next;
    return Boolean.TRUE.equals(jdbc.query(sql, anyRow, BoundNull.replaceNulls(predicate.values())));
  }

  public long count(SqlQuery query) {
    return count(query, entityType());
  }

  public long count(SqlQuery query, Class<E> cls) {
    requireFragment(query, "count");
    if (query.hasCountUnsafeClauses()) {
      throw new IllegalArgumentException(
          "count does not accept orderBy, groupBy, having, limit, or offset; "
              + "pass a filter-only query or call query.forCount()");
    }
    SqlQueryValidator.assertPlaceholderCount(query);
    String sql = String.format("SELECT COUNT(*) FROM %s %s", deriveEntityName(cls), query.sql());
    Long count = jdbc.queryForObject(sql, Long.class, BoundNull.replaceNulls(query.values()));
    return count != null ? count : 0L;
  }

  public int[] insertAll(List<E> entities) {
    int[] inserted =
        batchStatements(
            entities,
            entity -> {
              SqlClause insertClause = WithSql.getInsertClause(entity);
              return new BatchStatement(
                  String.format(
                      "INSERT INTO %s %s",
                      deriveEntityName(entity.getClass()), insertClause.clause()),
                  insertClause.values());
            });
    entities.forEach(entity -> WithSql.applyInsertedState(entity, Key.None));
    return inserted;
  }

  /**
   * Updates the entities as JDBC batches and returns the affected counts unchecked. Entities with a
   * {@link org.viablespark.persistence.dsl.Version} are checked, and any mismatch throws; they are
   * batched only on MariaDB and PostgreSQL, because other drivers may not report batch counts.
   */
  public int[] updateAll(List<E> entities) {
    int[] updated =
        writeStatements(
            "update",
            entities,
            entity -> {
              SqlClause updateClause = WithSql.getUpdateClause(entity);
              return new BatchStatement(
                  String.format(
                      "UPDATE %s %s", deriveEntityName(entity.getClass()), updateClause.clause()),
                  updateClause.values());
            });
    entities.forEach(WithSql::incrementVersion);
    return updated;
  }

  /** Deletes the entities as JDBC batches, checking versions like {@link #updateAll}. */
  public int[] deleteAll(List<E> entities) {
    int[] deleted =
        writeStatements(
            "delete",
            entities,
            entity -> {
              WithSql.validateKey(entity.getClass(), entity.getRefs());
              SqlClause predicate = deletePredicate(entity);
              return new BatchStatement(
                  String.format(
                      "DELETE FROM %s WHERE %s",
                      deriveEntityName(entity.getClass()), predicate.clause()),
                  predicate.values());
            });
    return deleted;
  }

  private void requireCurrentVersion(String operation, E entity) {
    if (WithSql.isVersioned(entity.getClass())) {
      throw new OptimisticLockingFailureException(
          String.format(
              "Cannot %s %s: version %d is stale or the row no longer exists",
              operation, describeEntity(entity), WithSql.requireVersion(entity)));
    }
  }

  /**
   * Calls {@link #save} for each entity, so it costs one network round trip per entity. Prefer
   * {@link #insertAll} or {@link #updateAll} unless the generated keys are needed.
   */
  public List<Optional<Key>> saveAll(List<E> entities) {
    List<Optional<Key>> keys = new ArrayList<>(entities.size());
    for (E entity : entities) {
      keys.add(save(entity));
    }
    return keys;
  }

  protected KeyHolder execWithKey(final String sql, final Object... args) {
    KeyHolder keyHolder = new GeneratedKeyHolder();
    jdbc.update(
        connection -> {
          PreparedStatement stmt =
              connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
          for (int i = 0; i < args.length; i++) {
            stmt.setObject(i + 1, args[i]);
          }
          return stmt;
        },
        keyHolder);

    return keyHolder;
  }

  private String deriveEntityName(Class<?> cls) {
    return WithSql.getEntityName(cls);
  }

  private String selectFrom(Class<?> cls, Collection<String> primaryKeyNames) {
    return "SELECT " + selectClause(cls, primaryKeyNames) + " FROM " + deriveEntityName(cls);
  }

  private String selectClause(Class<?> cls, Collection<String> primaryKeyNames) {
    if (primaryKeyNames == null || primaryKeyNames.isEmpty()) {
      return WithSql.getSelectClause(cls);
    }
    return WithSql.getSelectClause(cls, primaryKeyNames.toArray(String[]::new));
  }

  private String describeEntity(Persistable entity) {
    if (entity == null) {
      return "<null entity>";
    }
    StringBuilder description = new StringBuilder(entity.getClass().getName());
    try {
      if (entity.getRefs() != null) {
        description.append(" [").append(entity.getRefs()).append(']');
      }
    } catch (Exception ex) {
      log.debug("Unable to describe entity refs for {}", entity.getClass().getName(), ex);
    }
    return description.toString();
  }

  private void requireFragment(SqlQuery query, String method) {
    if (!query.isFragment()) {
      throw new IllegalArgumentException(
          method + " requires a SQL fragment; use SqlQuery.fragment(...)");
    }
  }

  private int update(String sql, Object[] arguments) {
    return jdbc.update(sql, BoundNull.replaceNulls(arguments));
  }

  private int[] writeStatements(
      String operation, List<E> entities, StatementFactory<E> statementFactory) {
    if (entities.stream().noneMatch(entity -> WithSql.isVersioned(entity.getClass()))) {
      return batchStatements(entities, statementFactory);
    }
    return executeGrouped(
        entities,
        statementFactory,
        (sql, rows) -> {
          int[] counts = countedUpdates(sql, rows);
          for (int i = 0; i < counts.length; i++) {
            if (counts[i] <= 0) {
              requireCurrentVersion(operation, entities.get(rows.get(i).index()));
            }
          }
          return counts;
        });
  }

  /**
   * Updates rows with a reliable count for each, in one batch where the driver is known to report
   * exact counts. Other drivers may hide them behind {@link Statement#SUCCESS_NO_INFO}, so their
   * rows are sent one by one.
   */
  private int[] countedUpdates(String sql, List<IndexedArgs> rows) {
    return jdbc.execute(
        (Connection connection) ->
            // MariaDB skips its uncounted bulk protocol when generated keys are requested. Others
            // must not be asked: PostgreSQL would return every column of every affected row.
            isMariaDb3(connection.getMetaData())
                ? connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)
                : connection.prepareStatement(sql),
        (PreparedStatement statement) -> {
          DatabaseMetaData driver = statement.getConnection().getMetaData();
          boolean batch = isMariaDb3(driver) || isPostgres(driver);
          BoundNull nulls = new BoundNull();
          int[] counts = new int[rows.size()];
          for (int i = 0; i < counts.length; i++) {
            Object[] arguments = nulls.replaceIn(rows.get(i).args());
            new ArgumentPreparedStatementSetter(arguments).setValues(statement);
            if (batch) {
              statement.addBatch();
            } else {
              counts[i] = statement.executeUpdate();
            }
          }
          return batch ? statement.executeBatch() : counts;
        });
  }

  private static boolean isMariaDb3(DatabaseMetaData driver) throws SQLException {
    return BoundNull.isMariaDb(driver) && driver.getDriverMajorVersion() >= 3;
  }

  private static boolean isPostgres(DatabaseMetaData driver) throws SQLException {
    return String.valueOf(driver.getDriverName()).startsWith("PostgreSQL");
  }

  private boolean supportsWindowCount() {
    Boolean cached = windowCountSupported;
    if (cached != null) {
      return cached;
    }
    boolean supported =
        Boolean.TRUE.equals(
            jdbc.execute((Connection connection) -> supportsWindowCount(connection.getMetaData())));
    windowCountSupported = supported;
    return supported;
  }

  static boolean supportsWindowCount(DatabaseMetaData metaData) throws SQLException {
    String product = metaData.getDatabaseProductName();
    if (product == null) {
      return false;
    }
    String lower = product.toLowerCase(Locale.ROOT);
    if (lower.contains("hsql")) {
      return false;
    }
    if (lower.contains("mariadb")) {
      int major = metaData.getDatabaseMajorVersion();
      int minor = metaData.getDatabaseMinorVersion();
      return major > 10 || (major == 10 && minor >= 2);
    }
    if (lower.contains("mysql")) {
      return metaData.getDatabaseMajorVersion() >= 8;
    }
    return lower.contains("postgres")
        || lower.contains("h2")
        || lower.contains("sqlite")
        || lower.contains("oracle")
        || lower.contains("sql server");
  }

  private BatchStatement buildStatement(E entity, StatementFactory<E> statementFactory) {
    try {
      return statementFactory.create(entity);
    } catch (Exception ex) {
      throw new RuntimeException("Failed to build batch statement", ex);
    }
  }

  private int[] batchStatements(List<E> entities, StatementFactory<E> statementFactory) {
    return executeGrouped(
        entities,
        statementFactory,
        (sql, rows) -> {
          BoundNull nulls = new BoundNull();
          return jdbc.batchUpdate(
              sql, rows.stream().map(row -> nulls.replaceIn(row.args())).toList());
        });
  }

  private int[] executeGrouped(
      List<E> entities, StatementFactory<E> statementFactory, BatchExecutor executor) {
    int[] results = new int[entities.size()];
    Map<String, List<IndexedArgs>> grouped = new LinkedHashMap<>();
    for (int i = 0; i < entities.size(); i++) {
      BatchStatement statement = buildStatement(entities.get(i), statementFactory);
      grouped
          .computeIfAbsent(statement.sql(), ignored -> new ArrayList<>())
          .add(new IndexedArgs(i, statement.args()));
    }

    for (Map.Entry<String, List<IndexedArgs>> entry : grouped.entrySet()) {
      int[] batchResult = executor.execute(entry.getKey(), entry.getValue());
      for (int i = 0; i < batchResult.length; i++) {
        results[entry.getValue().get(i).index()] = batchResult[i];
      }
    }
    return results;
  }

  private Key resolveInsertedKey(E entity, KeyHolder keyHolder) throws Exception {
    List<String> primaryKeys = WithSql.getPrimaryKeys(entity.getClass());
    Key resolved = WithSql.getEntityKey(entity);
    Map<String, Object> generated = keyHolder.getKeys();
    if (generated == null || generated.isEmpty() || primaryKeys.isEmpty()) {
      return resolved.count() == primaryKeys.size() ? resolved : Key.None;
    }

    Key result = new Key();
    for (String primaryKey : primaryKeys) {
      Object value =
          generated.entrySet().stream()
              .filter(entry -> entry.getKey().equalsIgnoreCase(primaryKey))
              .map(Map.Entry::getValue)
              .findFirst()
              .orElseGet(() -> resolved.findPart(primaryKey).map(Pair::getValue).orElse(null));
      if (value == null && primaryKeys.size() == 1 && generated.size() == 1) {
        value = generated.values().iterator().next();
      }
      if (value == null) {
        return resolved;
      }
      result.add(primaryKey, value);
    }
    return result;
  }

  private List<String> primaryKeyNames(Class<?> cls, SqlQuery query) {
    List<String> primaryKeys = WithSql.getPrimaryKeys(cls);
    if (!primaryKeys.isEmpty()) {
      return primaryKeys;
    }
    String queryPrimaryKey = query.getPrimaryKeyName();
    return queryPrimaryKey == null || queryPrimaryKey.isBlank()
        ? List.of()
        : List.of(queryPrimaryKey);
  }

  private List<String> keyNames(Key key) {
    if (key == null) {
      return List.of();
    }
    return key.parts().stream().map(Pair::getKey).toList();
  }

  private SqlClause deletePredicate(E entity) {
    SqlClause key = keyPredicate(entity.getRefs());
    return WithSql.versionColumn(entity.getClass())
        .map(
            column ->
                new SqlClause(
                    key.clause() + " AND " + column + " = ?",
                    Stream.concat(
                            Arrays.stream(key.values()), Stream.of(WithSql.requireVersion(entity)))
                        .toArray()))
        .orElse(key);
  }

  private SqlClause keyPredicate(Key key) {
    if (key == null || key.count() == 0) {
      throw new IllegalArgumentException("A repository key must contain at least one column");
    }
    String clause =
        key.parts().stream()
            .map(part -> part.getKey() + " = ?")
            .collect(java.util.stream.Collectors.joining(" AND "));
    Object[] values = key.parts().stream().map(Pair::getValue).toArray();
    return new SqlClause(clause, values);
  }

  private void requireSingleAffectedRow(String operation, E entity, int affectedRows) {
    if (affectedRows == 0) {
      requireCurrentVersion(operation, entity);
    }
    if (affectedRows != 1) {
      throw new IllegalStateException(
          String.format(
              "Expected %s of %s to affect 1 row but affected %d",
              operation, describeEntity(entity), affectedRows));
    }
  }

  private Optional<Key> optionalIdentity(E entity) {
    Key refs = entity.getRefs();
    return refs == null || refs.count() == 0 ? Optional.empty() : Optional.of(refs);
  }

  @FunctionalInterface
  private interface StatementFactory<T> {
    BatchStatement create(T entity) throws Exception;
  }

  @FunctionalInterface
  private interface BatchExecutor {
    int[] execute(String sql, List<IndexedArgs> rows);
  }

  private record BatchStatement(String sql, Object[] args) {}

  private record IndexedArgs(int index, Object[] args) {}
}
