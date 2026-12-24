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

package org.viablespark.persistence.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.viablespark.persistence.BaseRepository;
import org.viablespark.persistence.Model;
import org.viablespark.persistence.Page;
import org.viablespark.persistence.dsl.Named;
import org.viablespark.persistence.dsl.PrimaryKey;
import org.viablespark.persistence.dsl.SqlQuery;

/** Runs the generated paging SQL on a real server, using a session-temporary table. */
class PagingIT {

  @Test
  void pagesCoverEveryRowOnceAndReportTheTotal() throws Exception {
    String url = System.getenv("DEMO_JDBC_URL");
    Assumptions.assumeTrue(url != null, "Set DEMO_JDBC_* to run live DB tests");
    try (Connection connection =
        DriverManager.getConnection(
            url, System.getenv("DEMO_JDBC_USER"), System.getenv("DEMO_JDBC_PASSWORD"))) {
      JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
      jdbc.execute(
          "CREATE TEMPORARY TABLE ge_paged (id BIGINT AUTO_INCREMENT PRIMARY KEY, title"
              + " VARCHAR(20))");
      BaseRepository<Paged> rows = new BaseRepository<>(jdbc, Paged.class) {};
      rows.insertAll(IntStream.range(0, 230).mapToObj(index -> new Paged()).toList());

      SqlQuery tied = new SqlQuery().where("id > ? -- all", 0).orderBy("title");
      Set<Object> seen = new HashSet<>();
      Page<Paged> page = rows.queryPage(tied, 25, 0);
      while (!page.items().isEmpty()) {
        page.items().forEach(row -> seen.add(row.getRefs().primary().getValue()));
        assertEquals(230, page.totalCount());
        page = rows.queryPage(tied, 25, page.offset() + 25);
      }
      assertEquals(230, seen.size());
      assertEquals(230, page.totalCount());

      SqlQuery projection =
          SqlQuery.statement("SELECT id, COUNT(*) OVER() AS total_count FROM ge_paged ORDER BY id");
      assertEquals(230, rows.queryPage(projection, (rs, row) -> rs.getLong(1), 25, 0).totalCount());
      assertEquals(
          230, rows.queryPage(projection, (rs, row) -> rs.getLong(1), 25, 500).totalCount());
      assertThrows(
          DataAccessException.class,
          () -> rows.querySlice(SqlQuery.fragment("ORDER BY id LIMIT 25"), 25));
    }
  }

  @Named("ge_paged")
  @PrimaryKey("id")
  public static class Paged extends Model {
    private String title;

    public String getTitle() {
      return title;
    }

    public void setTitle(String title) {
      this.title = title;
    }
  }
}
