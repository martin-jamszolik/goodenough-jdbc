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

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.JdbcUtils;
import org.springframework.util.ClassUtils;
import org.viablespark.persistence.dsl.Named;
import org.viablespark.persistence.dsl.Ref;
import org.viablespark.persistence.dsl.Skip;
import org.viablespark.persistence.dsl.WithSql;

public class PersistableRowMapper<E extends Persistable> implements RowMapper<E> {
  private final BeanPropertyRowMapper<E> propertyMapper;
  private final Class<E> mappedType;
  private final List<String> primaryKeys;
  private final List<NamedProperty> namedProperties;
  private final List<Reference> references;
  private static final Logger log = LoggerFactory.getLogger(PersistableRowMapper.class);
  private static final Map<
          Class<? extends Persistable>, PersistableRowMapper<? extends Persistable>>
      cachedMappers = new ConcurrentHashMap<>(100, 0.75f, 16);

  /**
   * To take advantage of a cached instance of RowMapper use the static method of() instead to
   * create an instance.
   */
  private PersistableRowMapper(Class<E> cls) {
    this.mappedType = cls;
    this.primaryKeys = WithSql.getPrimaryKeys(cls);
    this.namedProperties =
        WithSql.persistentGetters(cls).stream()
            .filter(method -> WithSql.getAnnotation(method, cls, Named.class).isPresent())
            .filter(method -> WithSql.getAnnotation(method, cls, Ref.class).isEmpty())
            .filter(method -> !WithSql.isCollectionLike(method.getReturnType()))
            .filter(method -> !method.getReturnType().equals(RefValue.class))
            .map(method -> namedProperty(method, cls))
            .toList();
    this.references =
        WithSql.persistentGetters(cls).stream()
            .filter(method -> WithSql.getAnnotation(method, cls, Ref.class).isPresent())
            .filter(method -> !WithSql.isCollectionLike(method.getReturnType()))
            .filter(
                method ->
                    WithSql.getPrimaryKeys(method.getReturnType()).size() == 1
                        || method.getReturnType().equals(RefValue.class))
            .filter(method -> isMappableReference(method, cls))
            .map(method -> reference(method, cls))
            .toList();
    this.propertyMapper = new ScalarPropertyMapper<>(cls, references);
  }

  /** Mapping facts that never change, so rows do not repeat reflection. */
  private record NamedProperty(Method getter, String column, Method setter) {}

  /** The constructor and key are null for a {@link RefValue}, which carries a label instead. */
  private record Reference(
      Method getter,
      String column,
      Method setter,
      String label,
      String keyName,
      Constructor<?> constructor) {}

  private static NamedProperty namedProperty(Method getter, Class<?> cls) {
    String column = WithSql.getAnnotation(getter, cls, Named.class).orElseThrow().value();
    return new NamedProperty(getter, column, setterOrNull(getter, cls));
  }

  private static Reference reference(Method getter, Class<?> cls) {
    Ref ref = WithSql.getAnnotation(getter, cls, Ref.class).orElseThrow();
    Class<?> target = getter.getReturnType();
    Method setter = setterOrNull(getter, cls);
    if (target.equals(RefValue.class)) {
      return new Reference(getter, ref.value(), setter, ref.label(), null, null);
    }
    String keyName = WithSql.getPrimaryKey(target).orElseThrow();
    String column = WithSql.columnName(getter, cls).orElse(keyName);
    Constructor<?> constructor = ClassUtils.getConstructorIfAvailable(target);
    return new Reference(getter, column, setter, "", keyName, constructor);
  }

  /** A missing setter is reported only when a row needs it. */
  private static Method setterOrNull(Method getter, Class<?> cls) {
    try {
      return WithSql.findSetter(cls, getter);
    } catch (NoSuchMethodException ex) {
      return null;
    }
  }

  /** Column positions of one result set; -1 when absent or not mapped. */
  private record Columns(int[] keys, int[] named, int[] references, int[] labels) {}

  /** Rejects an ambiguous reference column, unless the property is skipped anyway. */
  private static boolean isMappableReference(Method method, Class<?> cls) {
    try {
      WithSql.columnName(method, cls);
      return true;
    } catch (IllegalArgumentException ex) {
      if (WithSql.getAnnotation(method, cls, Skip.class).isPresent()) {
        return false;
      }
      throw ex;
    }
  }

  /** Leaves references to {@link #assignForeignRefs}, even when named like their raw column. */
  private static final class ScalarPropertyMapper<T> extends BeanPropertyRowMapper<T> {
    ScalarPropertyMapper(Class<T> mappedClass, List<Reference> references) {
      super(mappedClass);
      references.forEach(reference -> suppressProperty(WithSql.propertyName(reference.getter())));
    }
  }

  @SuppressWarnings("unchecked")
  public static <E extends Persistable> PersistableRowMapper<E> of(Class<E> cls) {
    return (PersistableRowMapper<E>)
        cachedMappers.computeIfAbsent(
            cls, (target) -> new PersistableRowMapper<>((Class<E>) target));
  }

  /**
   * Maps the current row. This shared instance locates the columns again for each row, because it
   * cannot assume that consecutive rows belong to one result set; repository queries do it once.
   */
  @Override
  public E mapRow(ResultSet rs, int rowNum) throws SQLException {
    return forOneQuery().mapRow(rs, rowNum);
  }

  /** Returns a mapper that locates the columns on its first row; use it for one result set only. */
  RowMapper<E> forOneQuery() {
    return new RowMapper<>() {
      private Columns columns;

      @Override
      public E mapRow(ResultSet rs, int rowNum) throws SQLException {
        Objects.requireNonNull(rs, "ResultSet must not be null");
        try {
          if (columns == null) {
            columns = locateColumns(rs);
          }
          return mapColumns(rs, rowNum, columns);
        } catch (Exception ex) {
          String message =
              String.format(
                  "Failed to map result set row %d to %s: %s",
                  rowNum, mappedType.getName(), ex.getMessage());
          log.error(message, ex);
          throw new SQLException(message, ex);
        }
      }
    };
  }

  private E mapColumns(ResultSet rs, int rowNum, Columns columns) throws Exception {
    var bean = Objects.requireNonNull(propertyMapper.mapRow(rs, rowNum));
    assignPrimaryKey(bean, rs, columns);
    assignForeignRefs(bean, rs, columns);
    assignNamedFields(bean, rs, columns);
    return bean;
  }

  private Columns locateColumns(ResultSet rs) throws SQLException {
    ResultSetMetaData metaData = rs.getMetaData();
    String[] labels = new String[metaData.getColumnCount()];
    for (int i = 0; i < labels.length; i++) {
      labels[i] = JdbcUtils.lookupColumnName(metaData, i + 1);
    }
    Columns columns =
        new Columns(
            positions(labels, primaryKeys),
            positions(labels, namedProperties.stream().map(NamedProperty::column).toList()),
            positions(labels, references.stream().map(Reference::column).toList()),
            positions(labels, references.stream().map(Reference::label).toList()));
    if (log.isDebugEnabled()) {
      for (int i = 0; i < columns.named().length; i++) {
        if (columns.named()[i] < 0) {
          log.debug(
              "Result set for {} is missing column '{}' required by @Named on {}",
              mappedType.getSimpleName(),
              namedProperties.get(i).column(),
              namedProperties.get(i).getter().getName());
        }
      }
    }
    return columns;
  }

  private static int[] positions(String[] labels, List<String> names) {
    return names.stream()
        .mapToInt(
            name -> {
              for (int i = 0; i < labels.length; i++) {
                if (!name.isBlank() && name.equalsIgnoreCase(labels[i])) {
                  return i + 1;
                }
              }
              return -1;
            })
        .toArray();
  }

  /**
   * Maps the current row without throwing a checked {@link SQLException}, suitable for nested Java
   * lambdas such as {@link java.util.Map#computeIfAbsent}. Any {@link SQLException} is translated
   * to Spring's {@link UncategorizedSQLException}.
   */
  public E mapRowUnchecked(ResultSet rs, int rowNum) {
    try {
      return mapRow(rs, rowNum);
    } catch (SQLException ex) {
      throw new UncategorizedSQLException(
          "Map row " + rowNum + " to " + mappedType.getName(), null, ex);
    }
  }

  private void assignPrimaryKey(Persistable e, ResultSet rs, Columns columns) throws Exception {
    if (!primaryKeys.isEmpty()) {
      Key key = new Key();
      for (int i = 0; i < primaryKeys.size(); i++) {
        String columnName = primaryKeys.get(i);
        if (columns.keys()[i] < 0) {
          throw missingColumn("Primary key mapping for " + mappedType.getName(), columnName);
        }
        Object pkValue = rs.getObject(columns.keys()[i]);
        if (pkValue == null) {
          throw new SQLException(String.format("Primary key column '%s' was null", columnName));
        }
        key.add(columnName, pkValue);
      }
      e.setRefs(key);
    }
  }

  private void assignNamedFields(Persistable entity, ResultSet rs, Columns columns)
      throws Exception {
    for (int i = 0; i < columns.named().length; i++) {
      int index = columns.named()[i];
      if (index > 0) {
        NamedProperty property = namedProperties.get(i);
        Object value = readValue(rs, index, property.getter().getReturnType());
        invokeSetter(entity, property.getter(), property.setter(), value);
      }
    }
  }

  protected static boolean isIntegerType(Class<?> parameterType) {
    return parameterType == int.class || parameterType == Integer.class;
  }

  protected static boolean isBooleanType(Class<?> parameterType) {
    return parameterType == boolean.class || parameterType == Boolean.class;
  }

  protected static boolean isLongType(Class<?> parameterType) {
    return parameterType == long.class || parameterType == Long.class;
  }

  /** Falls back to the conversions Spring applies to unannotated properties. */
  private static Object readValue(ResultSet rs, int index, Class<?> type) throws SQLException {
    Object value = interpolateValue(rs.getObject(index), type);
    if (value == null || ClassUtils.isAssignableValue(type, value)) {
      return value;
    }
    Object typed = JdbcUtils.getResultSetValue(rs, index, type);
    return ClassUtils.isAssignableValue(type, typed)
        ? typed
        : DefaultConversionService.getSharedInstance().convert(typed, type);
  }

  private static Object interpolateValue(Object value, Class<?> asType) {
    if (value == null) {
      return null;
    }

    if (value instanceof Number number && isIntegerType(asType)) {
      return Math.toIntExact(number.longValue());
    }

    if (value instanceof Number number && isLongType(asType)) {
      return number.longValue();
    }

    if (isBooleanType(asType)) {
      if (value instanceof Number number) {
        return number.longValue() != 0L;
      }
      if (value instanceof String stringValue) {
        return Boolean.parseBoolean(stringValue)
            || "1".equals(stringValue)
            || "Y".equalsIgnoreCase(stringValue)
            || "YES".equalsIgnoreCase(stringValue);
      }
    }

    if (asType == java.time.LocalDate.class) {
      if (value instanceof java.sql.Date date) {
        return date.toLocalDate();
      }
      if (value instanceof java.sql.Timestamp timestamp) {
        return timestamp.toLocalDateTime().toLocalDate();
      }
      if (value instanceof java.time.LocalDate) {
        return value;
      }
    }

    if (asType == java.time.LocalDateTime.class) {
      if (value instanceof java.sql.Timestamp timestamp) {
        return timestamp.toLocalDateTime();
      }
      if (value instanceof java.sql.Date date) {
        return date.toLocalDate().atStartOfDay();
      }
      if (value instanceof java.time.LocalDateTime) {
        return value;
      }
    }

    if (asType == java.time.LocalTime.class) {
      if (value instanceof java.sql.Time time) {
        return time.toLocalTime();
      }
      if (value instanceof java.sql.Timestamp timestamp) {
        return timestamp.toLocalDateTime().toLocalTime();
      }
      if (value instanceof java.time.LocalTime) {
        return value;
      }
    }

    if (asType == java.util.UUID.class && value instanceof String stringValue) {
      return java.util.UUID.fromString(stringValue);
    }

    return value;
  }

  private void assignForeignRefs(Persistable entity, ResultSet rs, Columns columns)
      throws Exception {
    for (int i = 0; i < columns.references().length; i++) {
      Reference reference = references.get(i);
      int index = columns.references()[i];
      boolean refValue = reference.keyName() == null;
      if (refValue && reference.column().isBlank()) {
        throw new IllegalArgumentException(
            String.format(
                "@Ref on %s.%s requires a nonblank value attribute when used with RefValue",
                mappedType.getSimpleName(), reference.getter().getName()));
      }
      if (index < 0) {
        String property = mappedType.getSimpleName() + "." + reference.getter().getName();
        throw missingColumn("@Ref mapping for " + property, reference.column());
      }
      Object key = rs.getObject(index);
      Object target = null;
      if (key != null && refValue) {
        int labelIndex = columns.labels()[i];
        String label = labelIndex > 0 ? rs.getString(labelIndex) : null;
        target = new RefValue(label, Pair.of(reference.column(), key));
      } else if (key != null) {
        target = newReferenced(reference, key);
      }
      invokeSetter(entity, reference.getter(), reference.setter(), target);
    }
  }

  private static Persistable newReferenced(Reference reference, Object key) throws Exception {
    Class<?> type = reference.getter().getReturnType();
    Constructor<?> constructor =
        reference.constructor() != null ? reference.constructor() : type.getDeclaredConstructor();
    Persistable referenced = (Persistable) constructor.newInstance();
    referenced.setRefs(Key.of(reference.keyName(), key));
    return referenced;
  }

  private static SQLException missingColumn(String context, String columnName) {
    return new SQLException(
        String.format("%s: column '%s' not present in result set", context, columnName));
  }

  private void invokeSetter(Persistable entity, Method getter, Method setter, Object value)
      throws SQLException {
    if (setter == null) {
      throw new SQLException(
          String.format(
              "Setter '%s' for %s.%s not found",
              WithSql.setterName(getter), mappedType.getSimpleName(), getter.getName()));
    }
    try {
      setter.invoke(entity, value);
    } catch (IllegalAccessException | InvocationTargetException ex) {
      throw new SQLException(
          String.format(
              "Failed to invoke setter '%s' for %s.%s: %s",
              WithSql.setterName(getter),
              mappedType.getSimpleName(),
              getter.getName(),
              ex.getMessage()),
          ex);
    }
  }
}
