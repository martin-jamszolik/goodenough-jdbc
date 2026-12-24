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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.viablespark.persistence.Key;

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
          + " approved_on DATE NULL, external_code VARCHAR(40), owner_key BIGINT, buyer_key BIGINT,"
          + " revision BIGINT DEFAULT 0";

  private static final BeanPropertyRowMapper<Item> MAPPER = new BeanPropertyRowMapper<>(Item.class);

  static final String SUMMARIES =
      "SELECT name,item_status,quantity,unit_price,external_code FROM ge_perf_item ";
  private static final RowMapper<ItemSummary> SUMMARY_BY_HAND =
      (rs, row) ->
          new ItemSummary(
              rs.getString("name"),
              rs.getString("item_status"),
              rs.getObject("quantity", Integer.class),
              rs.getBigDecimal("unit_price"),
              rs.getString("external_code"));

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

  List<Item> pageWithTotal(int limit) {
    return jdbc.query(
        SELECT.replace(
                " FROM", ",(SELECT COUNT(*) FROM ge_perf_item WHERE item_key > ?) total FROM")
            + "WHERE item_key > ? ORDER BY item_key LIMIT "
            + limit,
        MAPPER,
        0,
        0);
  }

  Item findByHand(long key) {
    return jdbc.queryForObject(
        SELECT + "WHERE item_key = ?", (rs, row) -> mapByHand(rs, new Item()), key);
  }

  List<Item> listByHand(int limit) {
    return jdbc.query(
        SELECT + "WHERE item_key > ? ORDER BY item_key LIMIT " + limit,
        (rs, row) -> mapByHand(rs, new Item()),
        0);
  }

  List<LinkedItem> listLinkedByHand(int limit) {
    return jdbc.query(
        SELECT.replace(" FROM", ",owner_key,buyer_key FROM")
            + "WHERE item_key > ? ORDER BY item_key LIMIT "
            + limit,
        (rs, row) -> {
          LinkedItem item = mapByHand(rs, new LinkedItem());
          item.setOwner(LinkedItem.reference(rs.getLong("owner_key")));
          item.setBuyer(LinkedItem.reference(rs.getLong("buyer_key")));
          return item;
        },
        0);
  }

  List<ItemSummary> summariesByHand(int limit) {
    return jdbc.query(
        SUMMARIES + "WHERE item_key > ? ORDER BY item_key LIMIT " + limit, SUMMARY_BY_HAND, 0);
  }

  private static <T extends Item> T mapByHand(ResultSet rs, T item) throws SQLException {
    item.setRefs(Key.of("item_key", rs.getLong("item_key")));
    item.setName(rs.getString("name"));
    item.setStatus(rs.getString("status"));
    item.setQuantity(rs.getObject("quantity", Integer.class));
    item.setUnitPrice(rs.getBigDecimal("unit_price"));
    item.setDueDate(rs.getObject("due_date", LocalDate.class));
    item.setCreatedAt(rs.getObject("created_at", LocalDateTime.class));
    item.setActive(rs.getObject("active", Boolean.class));
    item.setDescription(rs.getString("description"));
    item.setNotes(rs.getString("notes"));
    item.setApprovedBy(rs.getObject("approved_by", Long.class));
    item.setApprovedOn(rs.getObject("approved_on", LocalDate.class));
    item.setExternalCode(rs.getString("external_code"));
    return item;
  }
}
