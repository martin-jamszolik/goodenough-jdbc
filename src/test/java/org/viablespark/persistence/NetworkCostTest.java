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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.viablespark.persistence.dsl.Named;
import org.viablespark.persistence.dsl.PrimaryKey;
import org.viablespark.persistence.dsl.SqlQuery;
import org.viablespark.persistence.dsl.Version;

/**
 * Guards the number of driver calls that reach the network. HSQLDB runs the SQL behind a proxy that
 * identifies itself as another driver; {@code ./gradlew roundTrips} measures the real thing.
 */
class NetworkCostTest {

  private static final String MARIADB = "MariaDB Connector/J";

  private EmbeddedDatabase db;
  private final List<String> networkCalls = new ArrayList<>();
  private final List<String> preparedWithKeys = new ArrayList<>();
  private boolean hideBatchCounts;

  @BeforeEach
  void createTables() {
    db =
        new EmbeddedDatabaseBuilder()
            .generateUniqueName(true)
            .setType(EmbeddedDatabaseType.HSQL)
            .build();
    new JdbcTemplate(db)
        .execute(
            "CREATE TABLE ticket (id BIGINT IDENTITY PRIMARY KEY, title VARCHAR(20),"
                + " notes VARCHAR(20), revision BIGINT DEFAULT 0)");
  }

  @AfterEach
  void shutDown() {
    db.shutdown();
  }

  @Test
  void singleEntityCallsCostOneTripEvenWithNulls() {
    BaseRepository<Ticket> tickets = repository(MARIADB, Ticket.class);
    Ticket ticket = ticket("a");
    assertTrips(1, () -> tickets.save(ticket));
    long id = ((Number) ticket.getRefs().primary().getValue()).longValue();
    Map<String, Object> clearNotes = new HashMap<>();
    clearNotes.put("notes", null);

    assertTrips(1, () -> tickets.save(ticket));
    assertTrips(1, () -> tickets.updateFields(ticket, "notes"));
    assertTrips(1, () -> tickets.updateWhere(clearNotes, new SqlQuery().where("id = ?", id)));
    assertTrips(1, () -> tickets.count(new SqlQuery().where("notes = ?", (Object) null)));
    assertTrips(1, () -> tickets.queryEntity(new SqlQuery().where("notes = ?", (Object) null)));
    assertTrips(1, () -> tickets.querySlice(new SqlQuery().orderBy("id"), 10));
    assertTrips(1, () -> tickets.queryPage(new SqlQuery().where("id = ?", id), 10, 0));
    assertTrips(2, () -> tickets.queryPage(new SqlQuery().where("id = ?", id), 10, 50));
    assertTrips(1, () -> tickets.queryOne(new SqlQuery().where("id = ?", id)));
    assertTrips(1, () -> tickets.findById(id));
    assertTrips(1, () -> assertTrue(tickets.exists(Key.of("id", id))));
    assertTrips(1, () -> tickets.delete(ticket));
    assertTrips(1, () -> assertFalse(tickets.exists(Key.of("id", id))));
  }

  @Test
  void batchesCostOneTripWhateverTheirSize() {
    BaseRepository<Ticket> tickets = repository(MARIADB, Ticket.class);
    assertTrips(1, () -> tickets.insertAll(List.of(ticket("a"), ticket("b"), ticket("c"))));
    List<Ticket> stored = tickets.queryEntity(new SqlQuery().orderBy("id"));
    assertTrips(1, () -> tickets.updateAll(stored));
    assertTrips(1, () -> tickets.deleteAll(stored));

    BaseRepository<VersionedTicket> versioned = repository(MARIADB, VersionedTicket.class);
    versioned.insertAll(List.of(versionedTicket("a"), versionedTicket("b")));
    List<VersionedTicket> loaded = versioned.queryEntity(new SqlQuery().orderBy("id"));
    assertTrips(1, () -> assertArrayEquals(new int[] {1, 1}, versioned.updateAll(loaded)));
    assertEquals(List.of(1L, 1L), loaded.stream().map(VersionedTicket::getRevision).toList());
    new JdbcTemplate(db).update("UPDATE ticket SET revision = 9 WHERE title = 'b'");
    assertThrows(OptimisticLockingFailureException.class, () -> versioned.updateAll(loaded));
    assertThrows(OptimisticLockingFailureException.class, () -> versioned.deleteAll(loaded));
  }

  @Test
  void staleVersionsAreDetectedWhenTheDriverHidesBatchCounts() {
    hideBatchCounts = true;
    BaseRepository<VersionedTicket> versioned = repository("Other Driver", VersionedTicket.class);
    versioned.insertAll(
        IntStream.range(0, 3).mapToObj(index -> versionedTicket("t" + index)).toList());
    List<VersionedTicket> loaded = versioned.queryEntity(new SqlQuery().orderBy("id"));

    assertArrayEquals(new int[] {1, 1, 1}, versioned.updateAll(loaded));
    new JdbcTemplate(db).update("UPDATE ticket SET revision = 9 WHERE title = 't1'");
    assertThrows(OptimisticLockingFailureException.class, () -> versioned.updateAll(loaded));
    assertThrows(OptimisticLockingFailureException.class, () -> versioned.deleteAll(loaded));
    assertEquals(1L, loaded.get(1).getRevision());
  }

  @Test
  void generatedKeysAreRequestedOnlyWhereTheyAreFree() {
    for (String driver : List.of("PostgreSQL JDBC Driver", "Other Driver", MARIADB)) {
      BaseRepository<VersionedTicket> versioned = repository(driver, VersionedTicket.class);
      versioned.insertAll(List.of(versionedTicket("a"), versionedTicket("b")));
      List<VersionedTicket> loaded = versioned.queryEntity(new SqlQuery().orderBy("id"));
      loaded.forEach(ticket -> ticket.setNotes("set"));
      preparedWithKeys.clear();
      assertTrips(driver.startsWith("Other") ? 2 : 1, () -> versioned.updateAll(loaded));
      assertTrips(driver.startsWith("Other") ? 2 : 1, () -> versioned.deleteAll(loaded));
      assertEquals(driver.equals(MARIADB) ? 2 : 0, preparedWithKeys.size(), driver);
    }
  }

  private void assertTrips(int expected, Runnable operation) {
    networkCalls.clear();
    operation.run();
    assertEquals(expected, networkCalls.size(), networkCalls::toString);
  }

  private <E extends Persistable> BaseRepository<E> repository(String driver, Class<E> type) {
    AbstractDataSource observed =
        new AbstractDataSource() {
          @Override
          public Connection getConnection() throws java.sql.SQLException {
            return observe(Connection.class, db.getConnection(), driver, null);
          }

          @Override
          public Connection getConnection(String user, String password) {
            throw new UnsupportedOperationException();
          }
        };
    return new BaseRepository<>(new JdbcTemplate(observed), type) {};
  }

  private <T> T observe(Class<T> api, T target, String driver, Connection owner) {
    return api.cast(
        Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] {api},
            (proxy, method, args) -> {
              String name = method.getName();
              if (name.startsWith("execute") || name.equals("getParameterMetaData")) {
                networkCalls.add(name);
              }
              if (name.equals("prepareStatement") && args.length > 1) {
                preparedWithKeys.add((String) args[0]);
              }
              if (name.equals("getDriverName")) {
                return driver;
              }
              if (name.equals("getDriverMajorVersion")) {
                return 3;
              }
              if (name.equals("getConnection") && owner != null) {
                return owner;
              }
              Object result;
              try {
                result = method.invoke(target, args);
              } catch (InvocationTargetException ex) {
                throw ex.getCause();
              }
              if (hideBatchCounts && name.equals("executeBatch")) {
                Arrays.fill((int[]) result, Statement.SUCCESS_NO_INFO);
              }
              if (result instanceof PreparedStatement statement) {
                return observe(PreparedStatement.class, statement, driver, (Connection) proxy);
              }
              return result instanceof DatabaseMetaData metaData
                  ? observe(DatabaseMetaData.class, metaData, driver, null)
                  : result;
            }));
  }

  private static Ticket ticket(String title) {
    Ticket ticket = new Ticket();
    ticket.setTitle(title);
    return ticket;
  }

  private static VersionedTicket versionedTicket(String title) {
    VersionedTicket ticket = new VersionedTicket();
    ticket.setTitle(title);
    return ticket;
  }

  @Named("ticket")
  @PrimaryKey("id")
  public static class Ticket extends Model {
    private String title;
    private String notes;

    public String getTitle() {
      return title;
    }

    public void setTitle(String title) {
      this.title = title;
    }

    public String getNotes() {
      return notes;
    }

    public void setNotes(String notes) {
      this.notes = notes;
    }
  }

  public static class VersionedTicket extends Ticket {
    private Long revision;

    @Version
    public Long getRevision() {
      return revision;
    }

    public void setRevision(Long revision) {
      this.revision = revision;
    }
  }
}
