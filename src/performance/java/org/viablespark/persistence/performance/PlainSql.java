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

package org.viablespark.persistence.performance;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;

/** The same operations as a careful developer would write them directly on JdbcTemplate. */
final class PlainSql {

  static final String COLUMNS =
      "name,item_status,quantity,unit_price,due_date,created_at,is_active,description,notes,"
          + "approved_by,approved_on,external_code";
  static final String SELECT =
      "SELECT item_key,name,item_status AS status,quantity,unit_price,due_date,created_at,"
          + "is_active AS active,description,notes,approved_by,approved_on,external_code"
          + " FROM ge_perf_item ";
  static final String INSERT =
      "INSERT INTO ge_perf_item (" + COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?)";
  static final String UPDATE =
      "UPDATE ge_perf_item SET " + COLUMNS.replace(",", "=?,") + "=? WHERE item_key=?";
  static final String CREATE_COLUMNS =
      "name VARCHAR(80), item_status VARCHAR(20), quantity INT, unit_price DECIMAL(12,2),"
          + " due_date DATE, created_at TIMESTAMP NULL, is_active BOOLEAN,"
          + " description VARCHAR(500), notes VARCHAR(500), approved_by BIGINT,"
          + " approved_on DATE NULL, external_code VARCHAR(40), revision BIGINT DEFAULT 0";

  private static final BeanPropertyRowMapper<Item> MAPPER = new BeanPropertyRowMapper<>(Item.class);

  private final JdbcTemplate jdbc;

  PlainSql(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  static Object[] values(Item item) {
    return new Object[] {
      item.getName(),
      item.getStatus(),
      item.getQuantity(),
      item.getUnitPrice(),
      item.getDueDate(),
      item.getCreatedAt(),
      item.getActive(),
      item.getDescription(),
      item.getNotes(),
      item.getApprovedBy(),
      item.getApprovedOn(),
      item.getExternalCode()
    };
  }

  static Object[] valuesAndKey(Item item, long key) {
    Object[] values = values(item);
    Object[] all = java.util.Arrays.copyOf(values, values.length + 1);
    all[values.length] = key;
    return all;
  }

  long insert(Item item) {
    GeneratedKeyHolder keys = new GeneratedKeyHolder();
    jdbc.update(
        connection ->
            prepareInsert(
                connection.prepareStatement(INSERT, Statement.RETURN_GENERATED_KEYS), values(item)),
        keys);
    return keys.getKeyList().get(0).values().stream()
        .map(Number.class::cast)
        .findFirst()
        .orElseThrow()
        .longValue();
  }

  private static PreparedStatement prepareInsert(PreparedStatement statement, Object[] values)
      throws SQLException {
    for (int i = 0; i < values.length; i++) {
      statement.setObject(i + 1, values[i]);
    }
    return statement;
  }

  int update(Item item, long key) {
    return jdbc.update(UPDATE, valuesAndKey(item, key));
  }

  Item find(long key) {
    return jdbc.queryForObject(SELECT + "WHERE item_key = ?", MAPPER, key);
  }

  List<Item> list(int limit) {
    return jdbc.query(SELECT + "WHERE item_key > ? ORDER BY item_key LIMIT " + limit, MAPPER, 0);
  }
}
