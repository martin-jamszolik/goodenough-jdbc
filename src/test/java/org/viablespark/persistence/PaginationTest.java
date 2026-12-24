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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.viablespark.persistence.dsl.Named;
import org.viablespark.persistence.dsl.PrimaryKey;
import org.viablespark.persistence.dsl.SqlQuery;

class PaginationTest {

  private EmbeddedDatabase db;
  private JdbcTemplate jdbc;
  private JdbcQueries queries;
  private BaseRepository<Entry> entries;

  @BeforeEach
  void setUp() {
    db =
        new EmbeddedDatabaseBuilder()
            .generateUniqueName(true)
            .setType(EmbeddedDatabaseType.HSQL)
            .build();
    jdbc = new JdbcTemplate(db);
    queries = new JdbcQueries(jdbc);
    jdbc.execute(
        "CREATE TABLE entry (id BIGINT IDENTITY PRIMARY KEY, category VARCHAR(20), title VARCHAR(40))");
    entries = new BaseRepository<>(jdbc, Entry.class) {};
    for (int i = 1; i <= 5; i++) {
      Entry entry = new Entry();
      entry.setCategory(i <= 3 ? "work" : "home");
      entry.setTitle("item-" + i);
      entries.save(entry);
    }
  }

  @AfterEach
  void tearDown() {
    db.shutdown();
  }

  @Test
  void pageAndSliceValueSemanticsAndValidation() {
    List<String> source = new ArrayList<>(List.of("a", "b"));
    Page<String> page = new Page<>(source, 5, 2, 0);
    source.add("c");
    assertEquals(List.of("a", "b"), page.items());
    assertTrue(page.hasNext());
    assertFalse(page.hasPrevious());
    assertEquals(3, page.totalPages());
    assertFalse(page.isEmpty());

    Page<String> last = new Page<>(List.of("e"), 5, 2, 4);
    assertFalse(last.hasNext());
    assertTrue(last.hasPrevious());

    Page<String> empty = new Page<>(List.of(), 0, 10, 0);
    assertTrue(empty.isEmpty());
    assertEquals(0, empty.totalPages());
    assertFalse(empty.hasNext());
    assertFalse(empty.hasPrevious());

    assertThrows(NullPointerException.class, () -> new Page<>(null, 0, 1, 0));
    assertThrows(IllegalArgumentException.class, () -> new Page<>(List.of(), -1, 1, 0));
    assertThrows(IllegalArgumentException.class, () -> new Page<>(List.of(), 0, 0, 0));
    assertThrows(IllegalArgumentException.class, () -> new Page<>(List.of(), 0, 1, -1));

    Slice<String> slice = new Slice<>(List.of("a"), 2, false);
    assertFalse(slice.isEmpty());
    assertTrue(new Slice<>(List.of(), 2, false).isEmpty());
    assertThrows(NullPointerException.class, () -> new Slice<>(null, 1, false));
    assertThrows(IllegalArgumentException.class, () -> new Slice<>(List.of(), 0, false));
  }

  @Test
  void sqlQueryCopyWithoutPagingAndForCountDoNotMutateOriginal() {
    SqlQuery original =
        new SqlQuery()
            .scope("category = ?", "work")
            .where("title LIKE ?", "item-%")
            .orderBy("id", SqlQuery.Direction.ASC)
            .paginate(2, 1);

    SqlQuery copy = original.copy();
    copy.andWhere("id > ?", 0);
    assertEquals(2, original.values().length);
    assertEquals(3, copy.values().length);
    assertEquals(2, original.getLimit());
    assertEquals(1, original.getOffset());
    assertTrue(original.hasPaging());

    SqlQuery unpaged = original.withoutPaging();
    assertFalse(unpaged.hasPaging());
    assertNull(unpaged.getLimit());
    assertNull(unpaged.getOffset());
    assertTrue(unpaged.sql().contains("ORDER BY id asc"));
    assertFalse(unpaged.sql().contains("LIMIT"));

    SqlQuery countable = original.forCount();
    assertFalse(countable.hasCountUnsafeClauses());
    assertFalse(countable.sql().contains("ORDER BY"));
    assertFalse(countable.sql().contains("LIMIT"));
    assertEquals(3L, entries.count(countable));

    SqlQuery raw = SqlQuery.statement("SELECT * FROM entry WHERE id = ?", 1L);
    SqlQuery rawCopy = raw.copy();
    assertEquals(raw.sql(), rawCopy.sql());
    assertThrows(IllegalStateException.class, raw::withoutPaging);
    assertThrows(IllegalStateException.class, raw::forCount);
  }

  @Test
  void countRejectsOrderingGroupingAndPagingClauses() {
    List<SqlQuery> unsafe =
        List.of(
            new SqlQuery().orderBy("id"),
            new SqlQuery().limit(5),
            new SqlQuery().offset(1),
            new SqlQuery().paginate(5, 1),
            new SqlQuery().groupBy("category"),
            new SqlQuery().groupBy("category").having("COUNT(*) > ?", 1));
    for (SqlQuery query : unsafe) {
      assertThrows(IllegalArgumentException.class, () -> entries.count(query), query::sql);
    }
  }

  @Test
  void entityQueryPageCoversAllFallbackCasesWithoutMutatingFilter() {
    SqlQuery filter = new SqlQuery().where("category = ?", "work").orderBy("id");

    Page<Entry> first = entries.queryPage(filter, 2, 0);
    assertEquals(List.of("item-1", "item-2"), titles(first.items()));
    assertEquals(3L, first.totalCount());
    assertTrue(first.hasNext());
    assertFalse(first.hasPrevious());
    assertEquals(2L, first.totalPages());
    assertFalse(filter.hasPaging());

    Page<Entry> last = entries.queryPage(filter, 2, 2);
    assertEquals(List.of("item-3"), titles(last.items()));
    assertEquals(3L, last.totalCount());
    assertFalse(last.hasNext());
    assertTrue(last.hasPrevious());

    Page<Entry> pastEnd = entries.queryPage(filter, 2, 10);
    assertTrue(pastEnd.isEmpty());
    assertEquals(3L, pastEnd.totalCount());
    assertFalse(pastEnd.hasNext());
    assertTrue(pastEnd.hasPrevious());

    Page<Entry> emptyAtZero =
        entries.queryPage(new SqlQuery().where("category = ?", "missing"), 5, 0);
    assertTrue(emptyAtZero.isEmpty());
    assertEquals(0L, emptyAtZero.totalCount());

    assertThrows(
        IllegalArgumentException.class,
        () -> entries.queryPage(SqlQuery.fragment("WHERE id > ?", 0), 2, 0));
    assertThrows(
        IllegalArgumentException.class, () -> entries.queryPage(new SqlQuery().limit(2), 2, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> entries.queryPage(new SqlQuery().groupBy("category"), 2, 0));
    assertThrows(IllegalArgumentException.class, () -> entries.queryPage(new SqlQuery(), 0, 0));
    assertThrows(IllegalArgumentException.class, () -> entries.queryPage(new SqlQuery(), 2, -1));
  }

  @Test
  void entityQuerySliceSupportsOffsetKeysetAndRawFragments() {
    SqlQuery ordered = new SqlQuery().orderBy("id");

    Slice<Entry> first = entries.querySlice(ordered, 2);
    assertEquals(List.of("item-1", "item-2"), titles(first.items()));
    assertTrue(first.hasNext());
    assertNull(ordered.getLimit());

    Slice<Entry> middle = entries.querySlice(new SqlQuery().orderBy("id").offset(2), 2);
    assertEquals(List.of("item-3", "item-4"), titles(middle.items()));
    assertTrue(middle.hasNext());

    Slice<Entry> last = entries.querySlice(new SqlQuery().orderBy("id").offset(4), 2);
    assertEquals(List.of("item-5"), titles(last.items()));
    assertFalse(last.hasNext());

    // Keyset pagination: fetch rows after item-3 in one trip without OFFSET.
    long cursorId = ((Number) middle.items().get(1).getRefs().primary().getValue()).longValue();
    Slice<Entry> keyset =
        entries.querySlice(new SqlQuery().where("id > ?", cursorId).orderBy("id"), 2);
    assertEquals(List.of("item-5"), titles(keyset.items()));
    assertFalse(keyset.hasNext());

    Slice<Entry> raw = entries.querySlice(SqlQuery.fragment("ORDER BY id LIMIT 3"), 2);
    assertEquals(List.of("item-1", "item-2"), titles(raw.items()));
    assertTrue(raw.hasNext());

    assertThrows(
        IllegalArgumentException.class, () -> entries.querySlice(new SqlQuery().limit(2), 2));
    assertThrows(IllegalArgumentException.class, () -> entries.querySlice(new SqlQuery(), 0));
  }

  @Test
  void jdbcQueriesPageAndSliceMapCleanRecordsWithoutTotalCountField() {
    // Scalar subquery mimics COUNT(*) OVER() on HSQLDB to test single-trip ResultSet extraction.
    SqlQuery composed =
        new SqlQuery()
            .selectColumns(
                "id",
                "title",
                "(SELECT COUNT(*) FROM entry WHERE category = 'work') AS total_count")
            .from("entry")
            .where("category = ?", "work")
            .orderBy("id");

    Page<EntryView> page = queries.queryPage(composed, EntryView.class, 2, 0);
    assertEquals(List.of("item-1", "item-2"), page.items().stream().map(EntryView::title).toList());
    assertEquals(3L, page.totalCount());
    assertTrue(page.hasNext());
    assertFalse(composed.hasPaging());

    // Custom total-count column alias and raw statement.
    SqlQuery raw =
        SqlQuery.statement(
            "SELECT id, title, (SELECT COUNT(*) FROM entry) AS all_rows"
                + " FROM entry ORDER BY id LIMIT 2 OFFSET 2");
    Page<EntryView> custom = queries.queryPage(raw, EntryView.class, "all_rows", 2, 2);
    assertEquals(
        List.of("item-3", "item-4"), custom.items().stream().map(EntryView::title).toList());
    assertEquals(5L, custom.totalCount());

    // RowMapper overload (including PersistableRowMapper).
    Page<Entry> mapped =
        queries.queryPage(
            SqlQuery.statement(
                "SELECT id, category, title, (SELECT COUNT(*) FROM entry) AS total_count"
                    + " FROM entry ORDER BY id LIMIT 2 OFFSET 0"),
            PersistableRowMapper.of(Entry.class),
            2,
            0);
    assertEquals(List.of("item-1", "item-2"), titles(mapped.items()));
    assertEquals(5L, mapped.totalCount());

    // Empty result returns totalCount = 0 cleanly.
    Page<EntryView> empty =
        queries.queryPage(
            SqlQuery.statement(
                "SELECT id, title, 99 AS total_count FROM entry WHERE category = ?", "none"),
            EntryView.class,
            5,
            0);
    assertTrue(empty.isEmpty());
    assertEquals(0L, empty.totalCount());

    // Missing total_count column fails loudly.
    assertThrows(
        DataAccessException.class,
        () ->
            queries.queryPage(
                SqlQuery.statement("SELECT id, title FROM entry ORDER BY id LIMIT 2"),
                EntryView.class,
                2,
                0));

    // Invalid arguments.
    assertThrows(
        IllegalArgumentException.class,
        () -> queries.queryPage(composed, EntryView.class, " ", 2, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> queries.queryPage(composed.copy().paginate(2, 0), EntryView.class, 2, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> queries.queryPage(new SqlQuery().where("id > 0"), EntryView.class, 2, 0));

    // Slices for projections, simple types, and custom RowMappers.
    SqlQuery proj = new SqlQuery().selectColumns("id", "title").from("entry").orderBy("id");
    Slice<EntryView> slice = queries.querySlice(proj, EntryView.class, 2);
    assertEquals(
        List.of("item-1", "item-2"), slice.items().stream().map(EntryView::title).toList());
    assertTrue(slice.hasNext());

    Slice<String> rawSlice =
        queries.querySlice(
            SqlQuery.statement("SELECT title FROM entry ORDER BY id LIMIT 6"), String.class, 5);
    assertEquals(5, rawSlice.items().size());
    assertFalse(rawSlice.hasNext());

    assertThrows(
        IllegalArgumentException.class,
        () -> queries.querySlice(proj.copy().limit(2), EntryView.class, 2));
  }

  @Test
  void entityQueryPageUsesSingleTripWindowCountWhenDatabaseSupportsIt() throws Exception {
    List<String> executedSql = new ArrayList<>();
    DataSource mockDs = mock(DataSource.class);
    Connection connection = mock(Connection.class);
    DatabaseMetaData metaData = mock(DatabaseMetaData.class);
    when(mockDs.getConnection()).thenReturn(connection);
    when(connection.getMetaData()).thenReturn(metaData);
    when(metaData.getDatabaseProductName()).thenReturn("MariaDB");
    when(metaData.getDatabaseMajorVersion()).thenReturn(10);
    when(metaData.getDatabaseMinorVersion()).thenReturn(6);

    // First call: page with rows -> 1 query using COUNT(*) OVER() AS _ge_total_count.
    PreparedStatement pageStmt = mock(PreparedStatement.class);
    ResultSet pageRs = mock(ResultSet.class);
    ResultSetMetaData pageMeta = mock(ResultSetMetaData.class);
    when(pageStmt.executeQuery()).thenReturn(pageRs);
    when(pageRs.getMetaData()).thenReturn(pageMeta);
    when(pageMeta.getColumnCount()).thenReturn(4);
    when(pageMeta.getColumnLabel(1)).thenReturn("id");
    when(pageMeta.getColumnLabel(2)).thenReturn("category");
    when(pageMeta.getColumnLabel(3)).thenReturn("title");
    when(pageMeta.getColumnLabel(4)).thenReturn("_ge_total_count");
    when(pageRs.next()).thenReturn(true, true, false);
    when(pageRs.getObject(1)).thenReturn(1L, 2L);
    when(pageRs.getObject(2)).thenReturn("work", "work");
    when(pageRs.getObject(3)).thenReturn("item-1", "item-2");
    when(pageRs.getString(2)).thenReturn("work", "work");
    when(pageRs.getString(3)).thenReturn("item-1", "item-2");
    when(pageRs.getLong(4)).thenReturn(42L);

    // Second call: empty page at offset 0 -> still 1 query, no fallback count.
    PreparedStatement emptyZeroStmt = mock(PreparedStatement.class);
    ResultSet emptyZeroRs = mock(ResultSet.class);
    when(emptyZeroStmt.executeQuery()).thenReturn(emptyZeroRs);
    when(emptyZeroRs.next()).thenReturn(false);

    // Third call: empty page at offset 10 -> 1 window query + 1 fallback COUNT(*).
    PreparedStatement emptyPastStmt = mock(PreparedStatement.class);
    ResultSet emptyPastRs = mock(ResultSet.class);
    when(emptyPastStmt.executeQuery()).thenReturn(emptyPastRs);
    when(emptyPastRs.next()).thenReturn(false);

    PreparedStatement countStmt = mock(PreparedStatement.class);
    ResultSet countRs = mock(ResultSet.class);
    ResultSetMetaData countMeta = mock(ResultSetMetaData.class);
    when(countStmt.executeQuery()).thenReturn(countRs);
    when(countRs.getMetaData()).thenReturn(countMeta);
    when(countMeta.getColumnCount()).thenReturn(1);
    when(countRs.next()).thenReturn(true, false);
    when(countRs.getLong(1)).thenReturn(42L);
    when(countRs.getObject(1)).thenReturn(42L);

    when(connection.prepareStatement(anyString()))
        .thenAnswer(
            inv -> {
              String sql = inv.getArgument(0);
              executedSql.add(sql);
              return switch (executedSql.size()) {
                case 1 -> pageStmt;
                case 2 -> emptyZeroStmt;
                case 3 -> emptyPastStmt;
                default -> countStmt;
              };
            });

    BaseRepository<Entry> repo = new BaseRepository<>(new JdbcTemplate(mockDs), Entry.class) {};

    Page<Entry> first =
        repo.queryPage(new SqlQuery().where("category = ?", "work").orderBy("id"), 2, 0);
    assertEquals(1, executedSql.size());
    assertTrue(executedSql.get(0).contains("COUNT(*) OVER() AS _ge_total_count"));
    assertEquals(42L, first.totalCount());
    assertEquals(2, first.items().size());
    assertTrue(first.hasNext());

    Page<Entry> emptyZero = repo.queryPage(new SqlQuery().where("category = ?", "none"), 2, 0);
    assertEquals(2, executedSql.size());
    assertEquals(0L, emptyZero.totalCount());

    Page<Entry> pastEnd =
        repo.queryPage(new SqlQuery().where("category = ?", "work").orderBy("id"), 2, 10);
    assertEquals(4, executedSql.size());
    assertTrue(executedSql.get(3).startsWith("SELECT COUNT(*) FROM entry"));
    assertFalse(executedSql.get(3).contains("ORDER BY"));
    assertEquals(42L, pastEnd.totalCount());
    assertTrue(pastEnd.isEmpty());
  }

  @Test
  void supportsWindowCountDetectsDatabasesAccurately() throws SQLException {
    assertTrue(BaseRepository.supportsWindowCount(meta("MariaDB", 10, 2)));
    assertTrue(BaseRepository.supportsWindowCount(meta("MariaDB", 11, 0)));
    assertFalse(BaseRepository.supportsWindowCount(meta("MariaDB", 10, 1)));
    assertTrue(BaseRepository.supportsWindowCount(meta("MySQL", 8, 0)));
    assertFalse(BaseRepository.supportsWindowCount(meta("MySQL", 5, 7)));
    assertTrue(BaseRepository.supportsWindowCount(meta("PostgreSQL", 16, 0)));
    assertTrue(BaseRepository.supportsWindowCount(meta("H2", 2, 2)));
    assertTrue(BaseRepository.supportsWindowCount(meta("SQLite", 3, 45)));
    assertTrue(BaseRepository.supportsWindowCount(meta("Oracle", 19, 0)));
    assertTrue(BaseRepository.supportsWindowCount(meta("Microsoft SQL Server", 16, 0)));
    assertFalse(BaseRepository.supportsWindowCount(meta("HSQL Database Engine", 2, 7)));
    assertFalse(BaseRepository.supportsWindowCount(meta(null, 0, 0)));
    assertFalse(BaseRepository.supportsWindowCount(meta("UnknownDB", 1, 0)));
  }

  private static DatabaseMetaData meta(String product, int major, int minor) throws SQLException {
    DatabaseMetaData md = mock(DatabaseMetaData.class);
    when(md.getDatabaseProductName()).thenReturn(product);
    when(md.getDatabaseMajorVersion()).thenReturn(major);
    when(md.getDatabaseMinorVersion()).thenReturn(minor);
    return md;
  }

  private static List<String> titles(List<Entry> list) {
    return list.stream().map(Entry::getTitle).toList();
  }

  public record EntryView(long id, String title) {}

  @Named("entry")
  @PrimaryKey("id")
  public static class Entry extends Model {
    private String category;
    private String title;

    public String getCategory() {
      return category;
    }

    public void setCategory(String category) {
      this.category = category;
    }

    public String getTitle() {
      return title;
    }

    public void setTitle(String title) {
      this.title = title;
    }
  }
}
