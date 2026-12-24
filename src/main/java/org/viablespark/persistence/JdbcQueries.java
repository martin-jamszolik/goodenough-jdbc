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

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.JdbcUtils;
import org.viablespark.persistence.dsl.SqlQuery;
import org.viablespark.persistence.validation.SqlQueryValidator;

/**
 * Entity-free query helper wrapping Spring's {@link JdbcTemplate} with {@link SqlQuery} validation,
 * {@link DataClassRowMapper} projections, and bounded single-row reads. Use directly (or subclass)
 * for read-only, cross-table, or reporting repositories that have no primary {@link Persistable}
 * entity.
 */
public class JdbcQueries {

  /** Underlying Spring {@link JdbcTemplate} exposed for explicit escape hatches. */
  protected final JdbcTemplate jdbc;

  private static final Logger log = LoggerFactory.getLogger(JdbcQueries.class);
  private static final String DEFAULT_TOTAL_COUNT_COLUMN = "total_count";

  /**
   * Creates a new query helper backed by the given {@link JdbcTemplate}.
   *
   * @param db non-null Spring JDBC template
   */
  @SuppressWarnings("exports")
  public JdbcQueries(JdbcTemplate db) {
    this.jdbc = Objects.requireNonNull(db, "JdbcTemplate must not be null");
  }

  /**
   * Executes a complete SQL statement and maps each row with the given Spring {@link RowMapper}.
   *
   * @param query complete SQL statement built with {@link SqlQuery}
   * @param mapper Spring row mapper backed by {@link ResultSet}
   * @param <T> row result type
   * @return mapped rows
   */
  public <T> List<T> queryRows(SqlQuery query, RowMapper<T> mapper) {
    requireStatement(query, "queryRows");
    SqlQueryValidator.assertPlaceholderCount(query);
    return queryRows(query.sql(), query.values(), mapper);
  }

  /**
   * Executes a complete SQL statement and maps rows to a DTO, record, or Kotlin data class via
   * Spring's {@link DataClassRowMapper}. Column aliases must match constructor parameter or bean
   * property names. Simple types such as {@code String}, {@code Long}, or an enum read the single
   * selected column instead.
   *
   * @param query complete SQL statement built with {@link SqlQuery}
   * @param projectionType target DTO/record class
   * @param <T> projection type
   * @return mapped projections
   */
  public <T> List<T> queryProjection(SqlQuery query, Class<T> projectionType) {
    requireStatement(query, "queryProjection");
    SqlQueryValidator.assertPlaceholderCount(query);
    return queryRows(query.sql(), query.values(), ProjectionMapper.of(projectionType));
  }

  /**
   * Executes a complete SQL statement expecting at most one row, mapped with the given {@link
   * RowMapper}. Throws {@link IllegalStateException} if more than one row matches.
   *
   * @param query complete SQL statement built with {@link SqlQuery}
   * @param mapper Spring row mapper backed by {@link ResultSet}
   * @param <T> row result type
   * @return single mapped row, or {@link Optional#empty()} when no rows match
   */
  public <T> Optional<T> queryRow(SqlQuery query, RowMapper<T> mapper) {
    requireStatement(query, "queryRow");
    SqlQueryValidator.assertPlaceholderCount(query);
    return singleResult(queryAtMostTwo(query.sql(), mapper, query.values()), query.sql());
  }

  /**
   * Executes a complete SQL statement expecting at most one row, mapped to a DTO, record, or Kotlin
   * data class via {@link DataClassRowMapper}, or to a simple type from its single column. Throws
   * {@link IllegalStateException} if more than one row matches.
   *
   * @param query complete SQL statement built with {@link SqlQuery}
   * @param projectionType target DTO/record class
   * @param <T> projection type
   * @return single mapped projection, or {@link Optional#empty()} when no rows match
   */
  public <T> Optional<T> queryProjectionOne(SqlQuery query, Class<T> projectionType) {
    requireStatement(query, "queryProjectionOne");
    SqlQueryValidator.assertPlaceholderCount(query);
    return singleResult(
        queryAtMostTwo(query.sql(), ProjectionMapper.of(projectionType), query.values()),
        query.sql());
  }

  /**
   * Executes a statement whose {@code SELECT} list includes a {@code total_count} column (for
   * example {@code COUNT(*) OVER() AS total_count}) and maps each row to a DTO or record without
   * requiring a {@code totalCount} field on the projection type.
   *
   * <p>{@code LIMIT} and {@code OFFSET} are added to the query, so it must not contain its own. A
   * page past the last row has no row to carry the total, so it costs a second query.
   *
   * <p>{@code COUNT(*) OVER()} makes the database build every matching row before it applies the
   * limit. For large results without grouping, a scalar subquery with the same filter is faster:
   * {@code (SELECT COUNT(*) FROM t WHERE ...) AS total_count}. Sort by a unique column last, or
   * rows that tie may repeat or go missing between pages.
   *
   * @param query complete SQL statement including a {@code total_count} column
   * @param projectionType target DTO/record class
   * @param limit page size (must be positive)
   * @param offset zero-based starting row offset
   * @param <T> projection type
   * @return single-trip page of projections
   */
  public <T> Page<T> queryPage(SqlQuery query, Class<T> projectionType, int limit, int offset) {
    return queryPage(
        query, ProjectionMapper.of(projectionType), DEFAULT_TOTAL_COUNT_COLUMN, limit, offset);
  }

  /**
   * Executes a statement whose {@code SELECT} list includes a named total-count column (for example
   * {@code COUNT(*) OVER() AS total_rows}) and maps each row to a DTO or record.
   *
   * @param query complete SQL statement including the total-count column
   * @param projectionType target DTO/record class
   * @param totalCountColumn result-set column label holding the total count
   * @param limit page size (must be positive)
   * @param offset zero-based starting row offset
   * @param <T> projection type
   * @return single-trip page of projections
   */
  public <T> Page<T> queryPage(
      SqlQuery query, Class<T> projectionType, String totalCountColumn, int limit, int offset) {
    return queryPage(query, ProjectionMapper.of(projectionType), totalCountColumn, limit, offset);
  }

  /**
   * Executes a statement whose {@code SELECT} list includes a {@code total_count} column and maps
   * each row with the given {@link RowMapper}.
   *
   * @param query complete SQL statement including a {@code total_count} column
   * @param mapper Spring row mapper backed by {@link ResultSet}
   * @param limit page size (must be positive)
   * @param offset zero-based starting row offset
   * @param <T> row result type
   * @return single-trip page of mapped rows
   */
  public <T> Page<T> queryPage(SqlQuery query, RowMapper<T> mapper, int limit, int offset) {
    return queryPage(query, mapper, DEFAULT_TOTAL_COUNT_COLUMN, limit, offset);
  }

  /**
   * Executes a statement whose {@code SELECT} list includes a named total-count column and maps
   * each row with the given {@link RowMapper}.
   *
   * @param query complete SQL statement including the total-count column
   * @param mapper Spring row mapper backed by {@link ResultSet}
   * @param totalCountColumn result-set column label holding the total count
   * @param limit page size (must be positive)
   * @param offset zero-based starting row offset
   * @param <T> row result type
   * @return single-trip page of mapped rows
   */
  public <T> Page<T> queryPage(
      SqlQuery query, RowMapper<T> mapper, String totalCountColumn, int limit, int offset) {
    requireStatement(query, "queryPage");
    Objects.requireNonNull(mapper, "RowMapper must not be null");
    requirePositiveLimit(limit);
    requireNonNegativeOffset(offset);
    if (totalCountColumn == null || totalCountColumn.isBlank()) {
      throw new IllegalArgumentException("Total count column name must not be blank");
    }
    SqlQueryValidator.assertPlaceholderCount(query);
    if (query.hasPaging()) {
      throw new IllegalArgumentException(
          "queryPage sets its own limit and offset; omit limit/offset/paginate on the SqlQuery");
    }
    Page<T> page =
        fetchPage(query.withPaging(limit, offset), mapper, limit, offset, totalCountColumn);
    if (!page.items().isEmpty() || offset == 0) {
      return page;
    }
    SqlQuery firstRow = (query.isRaw() ? query : query.forCount()).withLimit(1);
    long totalCount =
        jdbc.query(
            firstRow.sql(),
            (ResultSetExtractor<Long>) rs -> rs.next() ? readTotalCount(rs, totalCountColumn) : 0L,
            BoundNull.replaceNulls(firstRow.values()));
    return new Page<>(page.items(), totalCount, limit, offset);
  }

  /**
   * Executes a statement and returns up to {@code limit} projected rows plus a {@code hasNext}
   * flag, without computing a total row count. {@code LIMIT (limit + 1)} is added to the query,
   * preserving any {@code OFFSET} or keyset filter, so it must not contain its own limit.
   *
   * @param query complete SQL statement
   * @param projectionType target DTO/record class
   * @param limit maximum rows in the slice (must be positive)
   * @param <T> projection type
   * @return single-trip slice of projections
   */
  public <T> Slice<T> querySlice(SqlQuery query, Class<T> projectionType, int limit) {
    return querySlice(query, ProjectionMapper.of(projectionType), limit);
  }

  /**
   * Executes a statement and returns up to {@code limit} mapped rows plus a {@code hasNext} flag,
   * without computing a total row count.
   *
   * @param query complete SQL statement
   * @param mapper Spring row mapper backed by {@link ResultSet}
   * @param limit maximum rows in the slice (must be positive)
   * @param <T> row result type
   * @return single-trip slice of mapped rows
   */
  public <T> Slice<T> querySlice(SqlQuery query, RowMapper<T> mapper, int limit) {
    requireStatement(query, "querySlice");
    Objects.requireNonNull(mapper, "RowMapper must not be null");
    requirePositiveLimit(limit);
    SqlQueryValidator.assertPlaceholderCount(query);
    requireNoLimit(query);
    return fetchSlice(query.withLimit(limit + 1), mapper, limit);
  }

  protected <T> Optional<T> singleResult(List<T> results, String sql) {
    if (results.isEmpty()) {
      return Optional.empty();
    }
    if (results.size() > 1) {
      throw new IllegalStateException(
          String.format("Expected a single result for SQL [%s] but found %d", sql, results.size()));
    }
    return Optional.ofNullable(results.get(0));
  }

  protected <T> List<T> queryAtMostTwo(String sql, RowMapper<T> mapper, Object... args) {
    try {
      return jdbc.query(
          sql,
          (ResultSetExtractor<List<T>>) rs -> mapAtMostTwo(rs, forOneQuery(mapper)),
          BoundNull.replaceNulls(args));
    } catch (RuntimeException ex) {
      log.error("Failed to execute single-result query for SQL [{}]", sql, ex);
      throw ex;
    }
  }

  protected <T> List<T> queryRows(String sql, Object[] values, RowMapper<T> mapper) {
    return jdbc.query(sql, forOneQuery(mapper), BoundNull.replaceNulls(values));
  }

  /** Runs a query that already has its paging clauses. */
  <T> Page<T> fetchPage(
      SqlQuery paged, RowMapper<T> mapper, int limit, int offset, String totalCountColumn) {
    return jdbc.query(
        paged.sql(),
        (ResultSetExtractor<Page<T>>)
            rs -> mapPage(rs, forOneQuery(mapper), totalCountColumn, limit, offset),
        BoundNull.replaceNulls(paged.values()));
  }

  /** Runs a query that already asks for one row more than the slice holds. */
  <T> Slice<T> fetchSlice(SqlQuery limited, RowMapper<T> mapper, int limit) {
    return jdbc.query(
        limited.sql(),
        (ResultSetExtractor<Slice<T>>) rs -> mapSlice(rs, forOneQuery(mapper), limit),
        BoundNull.replaceNulls(limited.values()));
  }

  static void requireNoLimit(SqlQuery query) {
    if (query.getLimit() != null) {
      throw new IllegalArgumentException(
          "querySlice sets its own limit; omit limit/paginate on the SqlQuery");
    }
  }

  static void requirePositiveLimit(int limit) {
    if (limit <= 0) {
      throw new IllegalArgumentException("Limit must be positive");
    }
  }

  static void requireNonNegativeOffset(int offset) {
    if (offset < 0) {
      throw new IllegalArgumentException("Offset must be non-negative");
    }
  }

  @SuppressWarnings("unchecked")
  private static <T> RowMapper<T> forOneQuery(RowMapper<T> mapper) {
    return mapper instanceof PersistableRowMapper<?> shared
        ? (RowMapper<T>) shared.forOneQuery()
        : mapper;
  }

  protected void requireStatement(SqlQuery query, String method) {
    if (!query.isStatement()) {
      throw new IllegalArgumentException(
          method + " requires a complete SQL statement; use SqlQuery.statement(...)");
    }
  }

  private <T> List<T> mapAtMostTwo(ResultSet rs, RowMapper<T> mapper) throws SQLException {
    List<T> results = new ArrayList<>(2);
    int rowNum = 0;
    while (rs.next() && results.size() < 2) {
      results.add(mapper.mapRow(rs, rowNum++));
    }
    return results;
  }

  private <T> Page<T> mapPage(
      ResultSet rs, RowMapper<T> mapper, String totalCountColumn, int limit, int offset)
      throws SQLException {
    List<T> items = new ArrayList<>(Math.min(limit, 64));
    long totalCount = 0;
    int rowNum = 0;
    while (rs.next()) {
      if (rowNum == 0) {
        totalCount = readTotalCount(rs, totalCountColumn);
      }
      items.add(mapper.mapRow(rs, rowNum++));
    }
    return new Page<>(items, totalCount, limit, offset);
  }

  private <T> Slice<T> mapSlice(ResultSet rs, RowMapper<T> mapper, int limit) throws SQLException {
    List<T> items = new ArrayList<>(Math.min(limit, 64));
    int rowNum = 0;
    boolean hasNext = false;
    while (rs.next()) {
      if (items.size() == limit) {
        hasNext = true;
        break;
      }
      items.add(mapper.mapRow(rs, rowNum++));
    }
    return new Slice<>(items, limit, hasNext);
  }

  private static long readTotalCount(ResultSet rs, String column) throws SQLException {
    int index = findColumnIndex(rs, column);
    if (index < 0) {
      throw new SQLException("Total count column '" + column + "' not present in result set");
    }
    return rs.getLong(index);
  }

  private static int findColumnIndex(ResultSet rs, String columnName) throws SQLException {
    ResultSetMetaData metaData = rs.getMetaData();
    int count = metaData.getColumnCount();
    for (int i = 1; i <= count; i++) {
      if (columnName.equalsIgnoreCase(JdbcUtils.lookupColumnName(metaData, i))) {
        return i;
      }
    }
    return -1;
  }
}
