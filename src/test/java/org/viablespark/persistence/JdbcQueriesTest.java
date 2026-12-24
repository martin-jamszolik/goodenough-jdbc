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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.viablespark.persistence.dsl.SqlQuery;

class JdbcQueriesTest {

  private EmbeddedDatabase db;
  private JdbcQueries queries;

  public static final class ProposalSummary {
    private final Long id;
    private final String name;
    private final String contractorName;

    public ProposalSummary(Long id, String name, String contractorName) {
      this.id = id;
      this.name = name;
      this.contractorName = contractorName;
    }

    public Long id() {
      return id;
    }

    public String name() {
      return name;
    }

    public String contractorName() {
      return contractorName;
    }
  }

  @BeforeEach
  void setUp() {
    db = new EmbeddedDatabaseBuilder().addDefaultScripts().setName("JdbcQueriesTest").build();
    queries = new JdbcQueries(new JdbcTemplate(db));
  }

  @AfterEach
  void tearDown() {
    db.shutdown();
  }

  @Test
  void rejectsNullJdbcTemplate() {
    assertThrows(NullPointerException.class, () -> new JdbcQueries(null));
  }

  @Test
  void queryRowsSupportsDirectResultSetTypes() {
    List<LocalDate> deadlines =
        queries.queryRows(
            SqlQuery.statement(
                "SELECT submit_deadline FROM est_proposal WHERE submit_deadline IS NOT NULL ORDER BY pr_key"),
            (rs, rowNum) -> rs.getObject("submit_deadline", LocalDate.class));

    assertEquals(3, deadlines.size());
  }

  @Test
  void queryRowHandlesEmptySingleAndMultipleResults() {
    Optional<String> missing =
        queries.queryRow(
            SqlQuery.statement("SELECT sc_name FROM contractor WHERE sc_key = ?", -1L),
            (rs, rowNum) -> rs.getString("sc_name"));
    assertTrue(missing.isEmpty());

    Optional<String> single =
        queries.queryRow(
            SqlQuery.statement("SELECT sc_name FROM contractor WHERE sc_key = ?", 1L),
            (rs, rowNum) -> rs.getString("sc_name"));
    assertEquals(Optional.of("Mr Contractor"), single);

    assertThrows(
        IllegalStateException.class,
        () ->
            queries.queryRow(
                SqlQuery.statement("SELECT sc_name FROM contractor ORDER BY sc_key"),
                (rs, rowNum) -> rs.getString("sc_name")));
  }

  @Test
  void queryRowReturnsEmptyWhenSingleRowMapsToNull() {
    Optional<String> singleNull =
        queries.queryRow(
            SqlQuery.statement(
                "SELECT CAST(NULL AS VARCHAR(20)) AS note FROM contractor WHERE sc_key = ?", 1L),
            (rs, rowNum) -> rs.getString("note"));
    assertTrue(singleNull.isEmpty());

    assertThrows(
        IllegalStateException.class,
        () ->
            queries.queryRow(
                SqlQuery.statement("SELECT CAST(NULL AS VARCHAR(20)) AS note FROM contractor"),
                (rs, rowNum) -> rs.getString("note")));
  }

  @Test
  void queryProjectionAndProjectionOneSupportJoinedDtos() {
    SqlQuery query =
        new SqlQuery()
            .selectColumns(
                "p.pr_key AS id", "p.proposal_name AS name", "c.sc_name AS contractorName")
            .from("est_proposal p")
            .join("INNER JOIN contractor c ON c.sc_key = p.sc_key")
            .whereIn("p.pr_key", List.of(1L, 2L))
            .orderBy("p.pr_key", SqlQuery.Direction.ASC);

    List<ProposalSummary> summaries = queries.queryProjection(query, ProposalSummary.class);
    assertEquals(2, summaries.size());
    assertEquals(1L, summaries.get(0).id());

    Optional<ProposalSummary> one =
        queries.queryProjectionOne(
            SqlQuery.statement(
                "SELECT p.pr_key AS id, p.proposal_name AS name, c.sc_name AS contractorName "
                    + "FROM est_proposal p INNER JOIN contractor c ON c.sc_key = p.sc_key "
                    + "WHERE p.pr_key = ?",
                1L),
            ProposalSummary.class);
    assertTrue(one.isPresent());
    assertEquals("Mr Contractor", one.get().contractorName());
  }

  @Test
  void rejectsFragmentAndPropagatesDataAccessException() {
    assertThrows(
        IllegalArgumentException.class,
        () -> queries.queryRows(SqlQuery.fragment("WHERE pr_key = ?", 1L), (rs, i) -> i));
    assertThrows(
        DataAccessException.class,
        () ->
            queries.queryRow(
                SqlQuery.statement("SELECT * FROM missing_table"), (rs, i) -> rs.getString(1)));
  }

  @Test
  void worksAsReadOnlyRepositorySuperclass() {
    class ReportingRepository extends JdbcQueries {
      ReportingRepository(JdbcTemplate db) {
        super(db);
      }

      long totalContractors() {
        return queryRow(
                SqlQuery.statement("SELECT COUNT(*) AS cnt FROM contractor"),
                (rs, rowNum) -> rs.getLong("cnt"))
            .orElse(0L);
      }
    }

    assertEquals(2L, new ReportingRepository(new JdbcTemplate(db)).totalContractors());
  }
}
