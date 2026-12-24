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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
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
    assertFalse(page.items().isEmpty());

    Page<String> last = new Page<>(List.of("e"), 5, 2, 4);
    assertFalse(last.hasNext());
    assertTrue(last.hasPrevious());

    Page<String> empty = new Page<>(List.of(), 0, 10, 0);
    assertTrue(empty.items().isEmpty());
    assertEquals(0, empty.totalPages());
    assertFalse(empty.hasNext());
    assertFalse(empty.hasPrevious());

    assertThrows(NullPointerException.class, () -> new Page<>(null, 0, 1, 0));
    assertThrows(IllegalArgumentException.class, () -> new Page<>(List.of(), -1, 1, 0));
    assertThrows(IllegalArgumentException.class, () -> new Page<>(List.of(), 0, 0, 0));
    assertThrows(IllegalArgumentException.class, () -> new Page<>(List.of(), 0, 1, -1));

    Slice<String> slice = new Slice<>(List.of("a"), 2, false);
    assertFalse(slice.items().isEmpty());
    assertTrue(new Slice<>(List.of(), 2, false).items().isEmpty());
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
    assertTrue(pastEnd.items().isEmpty());
    assertEquals(3L, pastEnd.totalCount());
    assertFalse(pastEnd.hasNext());
    assertTrue(pastEnd.hasPrevious());

    Page<Entry> emptyAtZero =
        entries.queryPage(new SqlQuery().where("category = ?", "missing"), 5, 0);
    assertTrue(emptyAtZero.items().isEmpty());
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

    Slice<Entry> raw = entries.querySlice(SqlQuery.fragment("ORDER BY id"), 2);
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
                + " FROM entry ORDER BY id");
    Page<EntryView> custom = queries.queryPage(raw, EntryView.class, "all_rows", 2, 2);
    assertEquals(
        List.of("item-3", "item-4"), custom.items().stream().map(EntryView::title).toList());
    assertEquals(5L, custom.totalCount());

    // RowMapper overload (including PersistableRowMapper).
    Page<Entry> mapped =
        queries.queryPage(
            SqlQuery.statement(
                "SELECT id, category, title, (SELECT COUNT(*) FROM entry) AS total_count"
                    + " FROM entry ORDER BY id"),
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
    assertTrue(empty.items().isEmpty());
    assertEquals(0L, empty.totalCount());

    // Missing total_count column fails loudly.
    assertThrows(
        DataAccessException.class,
        () ->
            queries.queryPage(
                SqlQuery.statement("SELECT id, title FROM entry ORDER BY id"),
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
            SqlQuery.statement("SELECT title FROM entry ORDER BY id"), String.class, 5);
    assertEquals(5, rawSlice.items().size());
    assertFalse(rawSlice.hasNext());

    assertThrows(
        IllegalArgumentException.class,
        () -> queries.querySlice(proj.copy().limit(2), EntryView.class, 2));
  }

  @Test
  void projectionPagesPastTheEndStillReportTheTotal() {
    SqlQuery composed =
        new SqlQuery()
            .selectColumns("id", "title", "(SELECT COUNT(*) FROM entry) AS total_count")
            .from("entry")
            .orderBy("id");
    SqlQuery raw =
        SqlQuery.statement(
            "SELECT id, title, (SELECT COUNT(*) FROM entry) AS total_count FROM entry ORDER BY id");
    for (SqlQuery query : List.of(composed, raw)) {
      Page<EntryView> pastEnd = queries.queryPage(query, EntryView.class, 2, 10);
      assertTrue(pastEnd.items().isEmpty());
      assertEquals(5L, pastEnd.totalCount());
      assertEquals(3L, pastEnd.totalPages());
    }
  }

  @Test
  void rawSqlCannotHideRowsBehindItsOwnLimit() {
    SqlQuery fragment = SqlQuery.fragment("WHERE id > ? ORDER BY id", 0);
    assertTrue(entries.querySlice(fragment, 2).hasNext());
    SqlQuery statement = SqlQuery.statement("SELECT title FROM entry ORDER BY id -- all");
    assertTrue(queries.querySlice(statement, String.class, 4).hasNext());
    assertFalse(queries.querySlice(statement, String.class, 5).hasNext());

    assertThrows(
        DataAccessException.class,
        () -> entries.querySlice(SqlQuery.fragment("ORDER BY id LIMIT 2"), 2));
    assertThrows(
        DataAccessException.class,
        () ->
            queries.queryPage(
                SqlQuery.statement("SELECT id, title, 5 AS total_count FROM entry LIMIT 4"),
                EntryView.class,
                2,
                0));
  }

  @Test
  void entityPagesBreakTiesByPrimaryKey() {
    List<String> executed = new ArrayList<>();
    BaseRepository<Entry> observed =
        new BaseRepository<>(
            new JdbcTemplate(db) {
              @Override
              public <T> T query(String sql, ResultSetExtractor<T> extractor, Object... args) {
                executed.add(sql.substring(sql.lastIndexOf("ORDER BY")));
                return super.query(sql, extractor, args);
              }
            },
            Entry.class) {};

    observed.queryPage(new SqlQuery().orderBy("category", SqlQuery.Direction.DESC), 2, 0);
    observed.queryPage(new SqlQuery().orderBy("category DESC").orderBy("title"), 2, 0);
    observed.queryPage(
        new SqlQuery().orderBy("title").orderBy("ID", SqlQuery.Direction.DESC), 2, 0);
    observed.querySlice(new SqlQuery().orderBy("category"), 2);
    observed.querySlice(new SqlQuery(), 2);

    assertEquals(
        List.of(
            "ORDER BY category desc, id desc LIMIT 2 OFFSET 0",
            "ORDER BY category DESC, title, id asc LIMIT 2 OFFSET 0",
            "ORDER BY title, ID desc LIMIT 2 OFFSET 0",
            "ORDER BY category, id asc LIMIT 3",
            "ORDER BY id asc LIMIT 3"),
        executed);
  }

  @Test
  void entityPageCountsExactlyTheFilteredRows() {
    SqlQuery filter =
        new SqlQuery()
            .scope("category = ? -- owner", "work")
            .where("title = ? OR title = ? -- either", "item-1", "item-4")
            .orWhere("title = ?", "item-3");
    Page<Entry> page = entries.queryPage(filter, 1, 1);
    assertEquals(List.of("item-3"), titles(page.items()));
    assertEquals(2L, page.totalCount());

    Page<Entry> nullFilter =
        entries.queryPage(new SqlQuery().where("category = ?", (Object) null), 2, 0);
    assertEquals(0L, nullFilter.totalCount());
    assertThrows(
        IllegalArgumentException.class,
        () -> entries.queryPage(new SqlQuery().clause("ORDER BY title"), 2, 0));
  }

  @Test
  void groupedCountsExplainTheAlternative() {
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> entries.count(new SqlQuery().groupBy("category").forCount()));
    assertFalse(thrown.getMessage().contains("forCount"), thrown.getMessage());
  }

  @Test
  void pagesSurviveJson() throws Exception {
    ObjectMapper json = new ObjectMapper();
    Page<EntryView> page = new Page<>(List.of(new EntryView(1, "a")), 3, 1, 0);
    Slice<EntryView> slice = new Slice<>(List.of(new EntryView(1, "a")), 1, true);
    assertEquals(
        page,
        json.readValue(json.writeValueAsString(page), new TypeReference<Page<EntryView>>() {}));
    assertEquals(
        slice,
        json.readValue(json.writeValueAsString(slice), new TypeReference<Slice<EntryView>>() {}));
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
