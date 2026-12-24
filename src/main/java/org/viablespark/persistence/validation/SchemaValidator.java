package org.viablespark.persistence.validation;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import javax.sql.DataSource;
import org.viablespark.persistence.Key;
import org.viablespark.persistence.Persistable;
import org.viablespark.persistence.RefValue;
import org.viablespark.persistence.dsl.Ref;
import org.viablespark.persistence.dsl.Skip;
import org.viablespark.persistence.dsl.WithSql;
import org.viablespark.persistence.dsl.Write;

/**
 * Validates annotated {@link Persistable} types against the schema exposed by a {@link
 * javax.sql.DataSource}. This is intended to provide fast feedback when mappings drift from the
 * actual database definition.
 */
public final class SchemaValidator {

  private static final String[] TABLE_TYPES = {
    "TABLE", "BASE TABLE", "PARTITIONED TABLE", "FOREIGN TABLE", "VIEW", "MATERIALIZED VIEW"
  };

  private SchemaValidator() {}

  @SafeVarargs
  public static void assertMappings(
      DataSource dataSource, Class<? extends Persistable>... entityClasses) {
    assertMappings(dataSource, Arrays.asList(entityClasses));
  }

  public static void assertMappings(
      DataSource dataSource, Collection<Class<? extends Persistable>> entityClasses) {
    Objects.requireNonNull(dataSource, "DataSource must not be null");
    Objects.requireNonNull(entityClasses, "Entity collection must not be null");

    List<String> failures = new ArrayList<>();
    try (Connection connection = dataSource.getConnection()) {
      DatabaseMetaData metaData = connection.getMetaData();
      for (Class<? extends Persistable> entityClass : entityClasses) {
        validateEntity(entityClass, connection, failures);
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Failed to validate schema mappings", ex);
    }

    if (!failures.isEmpty()) {
      throw new IllegalStateException("Schema validation failed:\n" + String.join("\n", failures));
    }
  }

  private static void validateEntity(
      Class<? extends Persistable> entityClass, Connection connection, List<String> failures)
      throws SQLException {
    String configuredTable = resolveTableName(entityClass);
    DatabaseMetaData metaData = connection.getMetaData();
    List<Table> tables = findTables(connection, metaData, configuredTable);
    if (tables.size() != 1) {
      failures.add(
          tables.isEmpty()
              ? String.format(
                  "- Table '%s' for entity %s not found", configuredTable, entityClass.getName())
              : String.format(
                  "- Table '%s' for entity %s is ambiguous; qualify @Named with one of %s",
                  configuredTable,
                  entityClass.getName(),
                  tables.stream().map(Table::location).toList()));
      return;
    }
    Table table = tables.get(0);

    Set<String> tableColumns = loadColumns(metaData, table);
    if (tableColumns.isEmpty()) {
      failures.add(
          String.format(
              "- No column metadata available for entity %s (table '%s')",
              entityClass.getName(), table.name()));
      return;
    }

    List<String> declaredPrimaryKeys = WithSql.getPrimaryKeys(entityClass);
    PrimaryKeyMetadata primaryKeyMetadata = loadPrimaryKeys(metaData, table);
    List<String> actualPrimaryKeys = primaryKeyMetadata.columns();
    if (!table.isView()
        && !declaredPrimaryKeys.isEmpty()
        && primaryKeyMetadata.available()
        && !equalsIgnoreCase(declaredPrimaryKeys, actualPrimaryKeys)) {
      failures.add(
          String.format(
              "- Primary key for %s declares %s but table '%s' uses %s",
              entityClass.getName(), declaredPrimaryKeys, table.name(), actualPrimaryKeys));
    }

    Set<String> expectedColumns = collectExpectedColumns(entityClass, failures);
    expectedColumns.addAll(declaredPrimaryKeys);
    for (String column : expectedColumns) {
      if (!tableColumns.contains(column.toUpperCase(Locale.ROOT))) {
        failures.add(
            String.format(
                "- Column '%s' required by %s is missing in table '%s'",
                column, entityClass.getName(), table.name()));
      }
    }
  }

  private static Set<String> collectExpectedColumns(
      Class<? extends Persistable> entityClass, List<String> failures) {
    Set<String> columns = new LinkedHashSet<>();
    Map<String, String> insertable = new HashMap<>();
    Map<String, String> updatable = new HashMap<>();
    for (Method method : WithSql.persistentGetters(entityClass)) {
      if (WithSql.getAnnotation(method, entityClass, Skip.class).isPresent()
          || WithSql.isCollectionLike(method.getReturnType())
          || method.getReturnType().equals(Key.class)) {
        continue;
      }
      boolean reference = WithSql.getAnnotation(method, entityClass, Ref.class).isPresent();
      if (RefValue.class.equals(method.getReturnType()) && !reference) {
        continue;
      }

      Optional<String> column;
      try {
        column = WithSql.columnName(method, entityClass);
      } catch (IllegalArgumentException ex) {
        failures.add("- " + ex.getMessage());
        continue;
      }
      if (column.isEmpty()) {
        if (RefValue.class.equals(method.getReturnType())) {
          failures.add(
              String.format(
                  "- @Ref on %s.%s using RefValue requires a value attribute",
                  entityClass.getName(), method.getName()));
        }
        continue;
      }
      validateSetter(entityClass, method, failures);
      columns.add(column.get());

      Optional<Write> write = WithSql.getAnnotation(method, entityClass, Write.class);
      String duplicate = null;
      String columnKey = column.get().toUpperCase(Locale.ROOT);
      if (write.map(Write::insertable).orElse(true)) {
        duplicate = insertable.putIfAbsent(columnKey, method.getName());
      }
      if (write.map(Write::updatable).orElse(true)) {
        String existing = updatable.putIfAbsent(columnKey, method.getName());
        duplicate = duplicate == null ? existing : duplicate;
      }
      if (duplicate != null) {
        failures.add(
            String.format(
                "- Column '%s' is written by both %s and %s of %s",
                column.get(), duplicate, method.getName(), entityClass.getName()));
      }
    }
    try {
      WithSql.isVersioned(entityClass);
    } catch (IllegalArgumentException ex) {
      failures.add("- " + ex.getMessage());
    }
    return columns;
  }

  private static void validateSetter(
      Class<? extends Persistable> entityClass, Method getter, List<String> failures) {
    String setterName = WithSql.setterName(getter);
    try {
      WithSql.findSetter(entityClass, getter);
    } catch (NoSuchMethodException ex) {
      failures.add(
          String.format(
              "- Setter '%s' required for %s.%s is missing",
              setterName, entityClass.getName(), getter.getName()));
    }
  }

  /**
   * Finds the table as SQL would resolve it: an explicit qualifier wins, then the connection's
   * current schema. Matches elsewhere are returned as they are, so that several stay ambiguous.
   */
  private static List<Table> findTables(
      Connection connection, DatabaseMetaData metaData, String configuredName) throws SQLException {
    int separator = configuredName.lastIndexOf('.');
    String qualifier =
        separator < 0 ? null : unquoteIdentifier(configuredName.substring(0, separator));
    String name = unquoteIdentifier(configuredName.substring(separator + 1));
    boolean qualifiedByCatalog = qualifier != null && !metaData.supportsSchemasInTableDefinitions();
    String catalog = qualifiedByCatalog ? qualifier : connection.getCatalog();

    for (String candidate : candidates(name)) {
      List<Table> matches = new ArrayList<>();
      try (ResultSet tables = metaData.getTables(catalog, null, candidate, TABLE_TYPES)) {
        while (tables != null && tables.next()) {
          Table table =
              new Table(
                  tables.getString("TABLE_CAT"),
                  tables.getString("TABLE_SCHEM"),
                  tables.getString("TABLE_NAME"),
                  tables.getString("TABLE_TYPE"));
          boolean qualified =
              qualifier == null || qualifiedByCatalog || qualifier.equalsIgnoreCase(table.schema());
          if (candidate.equals(table.name()) && qualified) {
            matches.add(table);
          }
        }
      }
      if (!matches.isEmpty()) {
        String currentSchema = connection.getSchema();
        return matches.stream()
            .filter(table -> currentSchema != null && currentSchema.equals(table.schema()))
            .findFirst()
            .filter(table -> qualifier == null)
            .map(List::of)
            .orElse(matches);
      }
    }
    return List.of();
  }

  private static Set<String> loadColumns(DatabaseMetaData metaData, Table table)
      throws SQLException {
    Set<String> columns = new HashSet<>();
    try (ResultSet rs = metaData.getColumns(table.catalog(), table.schema(), table.name(), null)) {
      while (rs.next()) {
        String columnName = rs.getString("COLUMN_NAME");
        if (columnName != null && table.contains(rs)) {
          columns.add(columnName.toUpperCase(Locale.ROOT));
        }
      }
    }
    return columns;
  }

  private static PrimaryKeyMetadata loadPrimaryKeys(DatabaseMetaData metaData, Table table)
      throws SQLException {
    ResultSet primaryKeys = metaData.getPrimaryKeys(table.catalog(), table.schema(), table.name());
    if (primaryKeys == null) {
      return new PrimaryKeyMetadata(false, List.of());
    }
    Map<Integer, String> columnsBySequence = new TreeMap<>();
    try (primaryKeys) {
      while (primaryKeys.next()) {
        columnsBySequence.put(primaryKeys.getInt("KEY_SEQ"), primaryKeys.getString("COLUMN_NAME"));
      }
    }
    return new PrimaryKeyMetadata(
        true, columnsBySequence.values().stream().filter(Objects::nonNull).toList());
  }

  private static boolean equalsIgnoreCase(List<String> first, List<String> second) {
    if (first.size() != second.size()) {
      return false;
    }
    for (int index = 0; index < first.size(); index++) {
      if (!first.get(index).equalsIgnoreCase(second.get(index))) {
        return false;
      }
    }
    return true;
  }

  private record Table(String catalog, String schema, String name, String type) {
    boolean isView() {
      return type != null && type.toUpperCase(Locale.ROOT).contains("VIEW");
    }

    String location() {
      String qualifier = schema != null ? schema : catalog;
      return qualifier == null ? name : qualifier + "." + name;
    }

    /** Metadata lookups take LIKE patterns, where the underscore also matches other tables. */
    boolean contains(ResultSet column) throws SQLException {
      String tableName = column.getString("TABLE_NAME");
      String tableSchema = column.getString("TABLE_SCHEM");
      return (tableName == null || tableName.equals(name))
          && (tableSchema == null || tableSchema.equals(schema));
    }
  }

  private record PrimaryKeyMetadata(boolean available, List<String> columns) {}

  private static List<String> candidates(String name) {
    String identifier = unquoteIdentifier(name);
    return List.of(
        identifier, identifier.toUpperCase(Locale.ROOT), identifier.toLowerCase(Locale.ROOT));
  }

  private static String unquoteIdentifier(String name) {
    if (name != null
        && name.length() > 1
        && ((name.startsWith("`") && name.endsWith("`"))
            || (name.startsWith("\"") && name.endsWith("\"")))) {
      return name.substring(1, name.length() - 1);
    }
    return name;
  }

  private static String resolveTableName(Class<? extends Persistable> entityClass) {
    return WithSql.getEntityName(entityClass);
  }
}
