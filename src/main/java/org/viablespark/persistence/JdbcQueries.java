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
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeanUtils;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.SingleColumnRowMapper;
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
    return queryRows(query.sql(), query.values(), projectionMapper(projectionType));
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
        queryAtMostTwo(query.sql(), projectionMapper(projectionType), query.values()), query.sql());
  }

  private static <T> RowMapper<T> projectionMapper(Class<T> type) {
    return BeanUtils.isSimpleProperty(type)
        ? SingleColumnRowMapper.newInstance(type)
        : DataClassRowMapper.newInstance(type);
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
          (ResultSetExtractor<List<T>>) rs -> mapAtMostTwo(rs, mapper),
          BoundNull.replaceNulls(args));
    } catch (RuntimeException ex) {
      log.error("Failed to execute single-result query for SQL [{}]", sql, ex);
      throw ex;
    }
  }

  protected <T> List<T> queryRows(String sql, Object[] values, RowMapper<T> mapper) {
    return jdbc.query(sql, mapper, BoundNull.replaceNulls(values));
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
}
