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

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.viablespark.persistence.BaseRepository;
import org.viablespark.persistence.Key;
import org.viablespark.persistence.dsl.SqlQuery;

/**
 * Counts network round trips per repository call against a real MariaDB behind simulated latency,
 * next to the same work written directly on JdbcTemplate. Fails if the library needs more trips
 * than its budget. Works only on a session-temporary table.
 */
public final class RoundTripReport {

  private static final int ROWS = 100;
  private static final int ROUND_TRIP_MILLIS = 20;
  private static final Pattern HOST = Pattern.compile("//([^:/]+)(?::(\\d+))?/");

  private final LatencyProxy proxy;
  private final JdbcTemplate jdbc;
  private final BaseRepository<Item> items;
  private final BaseRepository<VersionedItem> versioned;
  private final PlainSql plain;
  private final List<String> overBudget = new ArrayList<>();

  private RoundTripReport(LatencyProxy proxy, JdbcTemplate jdbc) {
    this.proxy = proxy;
    this.jdbc = jdbc;
    this.items = new BaseRepository<>(jdbc, Item.class) {};
    this.versioned = new BaseRepository<>(jdbc, VersionedItem.class) {};
    this.plain = new PlainSql(jdbc);
  }

  public static void main(String[] args) throws Exception {
    String url = System.getenv("DEMO_JDBC_URL");
    if (url == null) {
      throw new IllegalStateException(
          "Set DEMO_JDBC_URL, DEMO_JDBC_USER and DEMO_JDBC_PASSWORD to measure round trips");
    }
    Matcher host = HOST.matcher(url);
    if (!host.find()) {
      throw new IllegalArgumentException("DEMO_JDBC_URL must contain //host:port/");
    }
    int port = host.group(2) == null ? 3306 : Integer.parseInt(host.group(2));
    try (LatencyProxy proxy = new LatencyProxy(host.group(1), port, ROUND_TRIP_MILLIS);
        Connection connection =
            DriverManager.getConnection(
                host.replaceFirst("//127.0.0.1:" + proxy.port() + "/"),
                System.getenv("DEMO_JDBC_USER"),
                System.getenv("DEMO_JDBC_PASSWORD"))) {
      JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
      jdbc.execute(
          "CREATE TEMPORARY TABLE ge_perf_item (item_key BIGINT AUTO_INCREMENT PRIMARY KEY, "
              + PlainSql.CREATE_COLUMNS
              + ")");
      RoundTripReport report = new RoundTripReport(proxy, jdbc);
      System.out.println(
          connection.getMetaData().getDriverName()
              + " "
              + connection.getMetaData().getDriverVersion());
      report.run();
      if (!report.overBudget.isEmpty()) {
        System.out.println("Over budget: " + String.join(", ", report.overBudget));
        System.exit(1);
      }
    }
  }

  private void run() {
    System.out.printf(
        "%-42s %8s %8s %8s %11s%n", "operation", "budget", "library", "plain", "library ms");
    Item loaded = Item.sample(1);
    items.save(loaded);
    long key = ((Number) loaded.getRefs().primary().getValue()).longValue();
    List<Item> samples = IntStream.range(0, ROWS).mapToObj(Item::sample).toList();

    measure(
        "save new, generated key",
        1,
        () -> items.save(Item.sample(1)),
        () -> plain.insert(Item.sample(1)));
    measure(
        "save existing, no nulls",
        1,
        () -> items.save(keyed(Item.complete(1), key)),
        () -> plain.update(Item.complete(1), key));
    measure(
        "save existing, null columns",
        1,
        () -> items.save(keyed(Item.sample(1), key)),
        () -> plain.update(Item.sample(1), key));
    measure(
        "updateFields, one null",
        1,
        () -> items.updateFields(keyed(Item.sample(1), key), "status", "notes"),
        () ->
            jdbc.update(
                "UPDATE ge_perf_item SET item_status=?,notes=? WHERE item_key=?",
                "OPEN",
                null,
                key));
    Map<String, Object> clearNotes = new HashMap<>();
    clearNotes.put("notes", null);
    measure(
        "updateWhere, one null",
        1,
        () -> items.updateWhere(clearNotes, new SqlQuery().where("item_key = ?", key)),
        () -> jdbc.update("UPDATE ge_perf_item SET notes=? WHERE item_key=?", null, key));
    measure("findById", 1, () -> items.findById(key), () -> plain.find(key));
    measure(
        "exists",
        1,
        () -> items.exists(Key.of("item_key", key)),
        () ->
            jdbc.query(
                "SELECT 1 FROM ge_perf_item WHERE item_key=?",
                (ResultSetExtractor<Boolean>) ResultSet::next,
                key));
    measure(
        "count",
        1,
        () -> items.count(new SqlQuery().where("item_key > ?", 0)),
        () ->
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM ge_perf_item WHERE item_key > ?", Long.class, 0));
    measure(
        "insertAll 100, null columns",
        1,
        () -> items.insertAll(samples),
        () -> jdbc.batchUpdate(PlainSql.INSERT, samples.stream().map(PlainSql::values).toList()));
    List<Item> stored =
        items.queryEntity(
            new SqlQuery().where("item_key > ?", key).orderBy("item_key").limit(ROWS));
    measure(
        "queryEntity 100 rows",
        1,
        () ->
            items.queryEntity(
                new SqlQuery().where("item_key > ?", 0).orderBy("item_key").limit(ROWS)),
        () -> plain.list(ROWS));
    measure(
        "queryPage 25 rows with total",
        1,
        () -> items.queryPage(new SqlQuery().where("item_key > ?", 0).orderBy("item_key"), 25, 0),
        () -> {
          plain.list(25);
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM ge_perf_item WHERE item_key > ?", Long.class, 0);
        });
    measure(
        "querySlice 25 rows",
        1,
        () -> items.querySlice(new SqlQuery().where("item_key > ?", 0).orderBy("item_key"), 25),
        () -> plain.list(26));
    measure(
        "updateAll 100, null columns",
        1,
        () -> items.updateAll(stored),
        () ->
            jdbc.batchUpdate(
                PlainSql.UPDATE,
                stored.stream().map(item -> PlainSql.valuesAndKey(item, keyOf(item))).toList()));
    List<VersionedItem> versions =
        versioned.queryEntity(
            new SqlQuery().where("item_key > ?", key).orderBy("item_key").limit(ROWS));
    measure(
        "updateAll 100, @Version",
        1,
        () -> versioned.updateAll(versions),
        () ->
            jdbc.batchUpdate(
                PlainSql.UPDATE,
                versions.stream().map(item -> PlainSql.valuesAndKey(item, keyOf(item))).toList()));
    measure(
        "saveAll 100 new, keys returned",
        ROWS,
        () -> items.saveAll(IntStream.range(0, ROWS).mapToObj(Item::sample).toList()),
        () -> samples.forEach(plain::insert));
    Iterator<Item> doomed = stored.iterator();
    measure(
        "delete",
        1,
        () -> items.delete(doomed.next()),
        () -> jdbc.update("DELETE FROM ge_perf_item WHERE item_key=?", keyOf(doomed.next())));
  }

  private static Item keyed(Item item, long key) {
    item.setRefs(Key.of("item_key", key));
    return item;
  }

  private static long keyOf(Item item) {
    return ((Number) item.getRefs().primary().getValue()).longValue();
  }

  private void measure(String name, int budget, Runnable library, Runnable baseline) {
    library.run();
    baseline.run();
    int plainTrips = trips(baseline);
    long start = System.nanoTime();
    int libraryTrips = trips(library);
    long millis = (System.nanoTime() - start) / 1_000_000;
    System.out.printf("%-42s %8d %8d %8d %11d%n", name, budget, libraryTrips, plainTrips, millis);
    if (libraryTrips > budget) {
      overBudget.add(name);
    }
  }

  private int trips(Runnable operation) {
    int before = proxy.trips();
    operation.run();
    return proxy.trips() - before;
  }
}
