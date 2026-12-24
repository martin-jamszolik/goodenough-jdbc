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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.viablespark.persistence.BaseRepository;
import org.viablespark.persistence.Model;
import org.viablespark.persistence.dsl.Named;
import org.viablespark.persistence.dsl.PrimaryKey;
import org.viablespark.persistence.dsl.SqlQuery;
import org.viablespark.persistence.dsl.Version;

/**
 * Proves that the real driver reports exact counts for versioned batches under every batch mode.
 */
class VersionedBatchIT {

  @ParameterizedTest
  @ValueSource(
      strings = {
        "useBulkStmts=false",
        "useBulkStmts=true",
        "rewriteBatchedStatements=true",
        "useServerPrepStmts=true",
        "useServerPrepStmts=true&useBulkStmts=true",
        "disablePipeline=true",
        "allowMultiQueries=true&useCompression=true"
      })
  void staleVersionsAreDetected(String option) throws Exception {
    String url = System.getenv("DEMO_JDBC_URL");
    Assumptions.assumeTrue(url != null, "Set DEMO_JDBC_* to run live DB tests");
    try (Connection connection =
        DriverManager.getConnection(
            url + (url.contains("?") ? "&" : "?") + option,
            System.getenv("DEMO_JDBC_USER"),
            System.getenv("DEMO_JDBC_PASSWORD"))) {
      JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
      jdbc.execute(
          "CREATE TEMPORARY TABLE ge_versioned (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
              + " title VARCHAR(20), revision BIGINT NOT NULL)");
      BaseRepository<Versioned> rows = new BaseRepository<>(jdbc, Versioned.class) {};
      rows.insertAll(List.of(new Versioned(), new Versioned(), new Versioned()));
      List<Versioned> loaded = rows.queryEntity(new SqlQuery().orderBy("id"));

      assertArrayEquals(new int[] {1, 1, 1}, rows.updateAll(loaded));
      jdbc.update(
          "UPDATE ge_versioned SET revision = 9 WHERE id = ?",
          loaded.get(1).getRefs().primary().getValue());
      assertThrows(OptimisticLockingFailureException.class, () -> rows.updateAll(loaded));
      assertThrows(OptimisticLockingFailureException.class, () -> rows.deleteAll(loaded));
    }
  }

  @Named("ge_versioned")
  @PrimaryKey("id")
  public static class Versioned extends Model {
    private String title;
    private Long revision;

    public String getTitle() {
      return title;
    }

    public void setTitle(String title) {
      this.title = title;
    }

    @Version
    public Long getRevision() {
      return revision;
    }

    public void setRevision(Long revision) {
      this.revision = revision;
    }
  }
}
