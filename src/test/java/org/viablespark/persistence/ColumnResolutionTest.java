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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.beans.ConstructorProperties;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.viablespark.persistence.dsl.Named;
import org.viablespark.persistence.dsl.PrimaryKey;
import org.viablespark.persistence.dsl.Ref;
import org.viablespark.persistence.dsl.SqlQuery;

/** Column positions are resolved once per query; results must match Spring's per-row lookup. */
class ColumnResolutionTest {

  private EmbeddedDatabase db;
  private JdbcTemplate jdbc;
  private JdbcQueries queries;

  @BeforeEach
  void createTable() {
    db =
        new EmbeddedDatabaseBuilder()
            .generateUniqueName(true)
            .setType(EmbeddedDatabaseType.HSQL)
            .build();
    jdbc = new JdbcTemplate(db);
    queries = new JdbcQueries(jdbc);
    jdbc.execute(
        "CREATE TABLE part (id BIGINT PRIMARY KEY, part_name VARCHAR(20), unit_price DECIMAL(9,2),"
            + " grade VARCHAR(9), made_on DATE, maker_id BIGINT)");
    jdbc.update("INSERT INTO part VALUES (1,'bolt',1.50,'FINE','2026-01-02',7)");
    jdbc.update("INSERT INTO part VALUES (2,NULL,NULL,NULL,NULL,NULL)");
  }

  @AfterEach
  void shutDown() {
    db.shutdown();
  }

  @Test
  void projectionsMatchSpring() {
    assertSameAsSpring("SELECT * FROM part ORDER BY id", Part.class);
    assertSameAsSpring(
        "SELECT made_on, unit_price AS \"unitPrice\", id, grade, part_name FROM part ORDER BY id",
        Part.class);
    assertSameAsSpring(
        "SELECT id, part_name AS \"partName\", 'other' AS part_name FROM part ORDER BY id",
        Name.class);
    assertSameAsSpring("SELECT id, maker_id FROM part WHERE id = 1", Primitives.class);
    assertSameAsSpring("SELECT id, part_name FROM part ORDER BY id", Mixed.class);
  }

  @Test
  void projectionFailuresMatchSpring() {
    assertSameFailure("SELECT id FROM part", Name.class);
    assertSameFailure("SELECT id, maker_id FROM part WHERE id = 2", Primitives.class);
    assertSameFailure("SELECT id, 'ROUGH' AS grade FROM part", Graded.class);
  }

  @Test
  void sharedEntityMapperFollowsEachResultSet() {
    BaseRepository<Component> components = new BaseRepository<>(jdbc, Component.class) {};
    PersistableRowMapper<Component> mapper = PersistableRowMapper.of(Component.class);
    for (String columns :
        List.of("id, part_name, maker_id", "maker_id, id, part_name", "part_name, maker_id, id")) {
      String sql = "SELECT " + columns + " FROM part ORDER BY id";
      for (List<Component> found :
          List.of(
              components.query(SqlQuery.statement(sql), mapper),
              jdbc.query(sql, mapper),
              jdbc.query(sql, (rs, row) -> mapper.mapRow(rs, row)))) {
        assertEquals("bolt", found.get(0).getLabel());
        assertEquals(7L, found.get(0).getMaker().getRefs().primary().getValue());
        assertEquals(1L, found.get(0).getRefs().primary().getValue());
        assertEquals(Optional.empty(), Optional.ofNullable(found.get(1).getMaker()));
      }
    }
  }

  @Test
  void referenceWithoutLabelIgnoresUnnamedColumns() throws SQLException {
    ResultSet rs = row(new String[] {"id", "", "maker_id"}, new String[] {"id", "", "maker_id"});
    when(rs.getObject(1)).thenReturn(1L);
    when(rs.getString(2)).thenReturn("unrelated");
    when(rs.getObject(3)).thenReturn(7L);

    RefValue maker = PersistableRowMapper.of(LabelFree.class).mapRow(rs, 0).getMaker();

    assertEquals(7L, maker.referenceValue());
    assertNull(maker.getValue());
  }

  @Test
  void columnNamesReplaceMissingLabels() throws SQLException {
    ResultSet rs = row(new String[] {null, ""}, new String[] {"id", "part_name"});
    when(rs.getObject(1)).thenReturn(3L);
    when(rs.getInt(1)).thenReturn(3);
    when(rs.getString(2)).thenReturn("nut");
    when(rs.getObject(2)).thenReturn("nut");

    assertEquals(new Name(3, "nut"), ProjectionMapper.of(Name.class).mapRow(rs, 0));
    Tag tag = PersistableRowMapper.of(Tag.class).mapRow(rs, 0);
    assertEquals("nut", tag.getText());
    assertEquals(3L, tag.getRefs().primary().getValue());
  }

  private static ResultSet row(String[] labels, String[] names) throws SQLException {
    ResultSet rs = mock(ResultSet.class);
    ResultSetMetaData metaData = mock(ResultSetMetaData.class);
    when(rs.getMetaData()).thenReturn(metaData);
    when(metaData.getColumnCount()).thenReturn(labels.length);
    for (int i = 0; i < labels.length; i++) {
      when(metaData.getColumnLabel(i + 1)).thenReturn(labels[i]);
      when(metaData.getColumnName(i + 1)).thenReturn(names[i]);
    }
    return rs;
  }

  private <T> void assertSameAsSpring(String sql, Class<T> type) {
    List<T> expected = jdbc.query(sql, DataClassRowMapper.newInstance(type));
    assertEquals(expected, queries.queryProjection(SqlQuery.statement(sql), type));
  }

  private <T> void assertSameFailure(String sql, Class<T> type) {
    RuntimeException expected =
        assertThrows(
            RuntimeException.class, () -> jdbc.query(sql, DataClassRowMapper.newInstance(type)));
    RuntimeException actual =
        assertThrows(
            RuntimeException.class, () -> queries.queryProjection(SqlQuery.statement(sql), type));
    assertEquals(expected.getClass(), actual.getClass());
  }

  enum Grade {
    FINE
  }

  record Part(
      Long id, String partName, BigDecimal unitPrice, Grade grade, Optional<LocalDate> madeOn) {}

  record Name(int id, String partName) {}

  record Primitives(int id, long makerId) {}

  record Graded(long id, Grade grade) {}

  /** Has a setter besides its constructor, so Spring's mapper must still handle it. */
  public static class Mixed {
    private final long id;
    private String partName;

    @ConstructorProperties("id")
    public Mixed(long id) {
      this.id = id;
    }

    public void setPartName(String partName) {
      this.partName = partName;
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Mixed mixed && toString().equals(mixed.toString());
    }

    @Override
    public int hashCode() {
      return Long.hashCode(id);
    }

    @Override
    public String toString() {
      return id + ":" + partName;
    }
  }

  @Named("part")
  @PrimaryKey("id")
  public static class Component extends Model {
    private String label;
    private Maker maker;

    @Named("part_name")
    public String getLabel() {
      return label;
    }

    public void setLabel(String label) {
      this.label = label;
    }

    @Ref("maker_id")
    public Maker getMaker() {
      return maker;
    }

    public void setMaker(Maker maker) {
      this.maker = maker;
    }
  }

  @PrimaryKey("id")
  public static class Tag extends Model {
    private String text;

    @Named("part_name")
    public String getText() {
      return text;
    }

    public void setText(String text) {
      this.text = text;
    }
  }

  @PrimaryKey("id")
  public static class LabelFree extends Model {
    private RefValue maker;

    @Ref("maker_id")
    public RefValue getMaker() {
      return maker;
    }

    public void setMaker(RefValue maker) {
      this.maker = maker;
    }
  }

  @PrimaryKey("id")
  public static class Maker extends Model {}
}
