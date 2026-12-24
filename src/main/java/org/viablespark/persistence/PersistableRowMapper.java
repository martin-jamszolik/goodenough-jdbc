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
  private final List<Method> namedMethods;
  private final List<Method> referenceMethods;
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
    this.namedMethods =
        WithSql.persistentGetters(cls).stream()
            .filter(method -> WithSql.getAnnotation(method, cls, Named.class).isPresent())
            .filter(method -> WithSql.getAnnotation(method, cls, Ref.class).isEmpty())
            .filter(method -> !WithSql.isCollectionLike(method.getReturnType()))
            .filter(method -> !method.getReturnType().equals(RefValue.class))
            .toList();
    this.referenceMethods =
        WithSql.persistentGetters(cls).stream()
            .filter(method -> WithSql.getAnnotation(method, cls, Ref.class).isPresent())
            .filter(method -> !WithSql.isCollectionLike(method.getReturnType()))
            .filter(
                method ->
                    WithSql.getPrimaryKeys(method.getReturnType()).size() == 1
                        || method.getReturnType().equals(RefValue.class))
            .filter(method -> isMappableReference(method, cls))
            .toList();
    this.propertyMapper = new ScalarPropertyMapper<>(cls, referenceMethods);
  }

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
    ScalarPropertyMapper(Class<T> mappedClass, List<Method> referenceMethods) {
      super(mappedClass);
      referenceMethods.forEach(method -> suppressProperty(WithSql.propertyName(method)));
    }
  }

  @SuppressWarnings("unchecked")
  public static <E extends Persistable> PersistableRowMapper<E> of(Class<E> cls) {
    return (PersistableRowMapper<E>)
        cachedMappers.computeIfAbsent(
            cls, (target) -> new PersistableRowMapper<>((Class<E>) target));
  }

  @Override
  public E mapRow(ResultSet rs, int rowNum) throws SQLException {
    Objects.requireNonNull(rs, "ResultSet must not be null");
    try {
      var bean = propertyMapper.mapRow(rs, rowNum);
      assignPrimaryKey(Objects.requireNonNull(bean), rs);
      assignForeignRefs(bean, rs);
      assignNamedFields(bean, rs);
      return bean;
    } catch (Exception ex) {
      String message =
          String.format(
              "Failed to map result set row %d to %s: %s",
              rowNum, mappedType.getName(), ex.getMessage());
      log.error(message, ex);
      throw new SQLException(message, ex);
    }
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

  private void assignPrimaryKey(Persistable e, ResultSet rs) throws Exception {
    List<String> primaryKeys = WithSql.getPrimaryKeys(e.getClass());
    if (!primaryKeys.isEmpty()) {
      Key key = new Key();
      for (String columnName : primaryKeys) {
        int columnIdx =
            requireColumnIndex(
                rs, columnName, String.format("Primary key mapping for %s", mappedType.getName()));
        Object pkValue = rs.getObject(columnIdx);
        if (pkValue == null) {
          throw new SQLException(String.format("Primary key column '%s' was null", columnName));
        }
        key.add(columnName, pkValue);
      }
      e.setRefs(key);
    }
  }

  private void assignNamedFields(Persistable entity, ResultSet rs) throws Exception {
    for (Method m : namedMethods) {
      var optionMethod = WithSql.getAnnotation(m, entity.getClass(), Named.class);

      var customField = optionMethod.orElseThrow().value();
      int index = columnIndex(rs, customField);
      if (index > 0) {
        invokeSetter(entity, m, readValue(rs, index, m.getReturnType()));
      } else {
        log.debug(
            "Result set for {} is missing column '{}' required by @Named on {}.{}",
            mappedType.getSimpleName(),
            customField,
            entity.getClass().getSimpleName(),
            m.getName());
      }
    }
  }

  private int columnIndex(ResultSet rs, String columnName) throws SQLException {
    ResultSetMetaData metaData = rs.getMetaData();
    int columnCount = metaData.getColumnCount();
    int index = -1;
    for (int i = 1; i <= columnCount; i++) {
      if (metaData.getColumnLabel(i).equalsIgnoreCase(columnName)) {
        index = i;
        break;
      }
    }
    return index;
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

  private void assignForeignRefs(Persistable entity, ResultSet rs) throws Exception {
    for (Method m : referenceMethods) {
      Class<?> foreignType = m.getReturnType();
      var ref = WithSql.getAnnotation(m, entity.getClass(), Ref.class).orElseThrow();

      if (foreignType.equals(RefValue.class)) {
        if (ref.value().isBlank()) {
          throw new IllegalArgumentException(
              String.format(
                  "@Ref on %s.%s requires a nonblank value attribute when used with RefValue",
                  entity.getClass().getSimpleName(), m.getName()));
        }

        int valueIdx =
            requireColumnIndex(
                rs,
                ref.value(),
                String.format(
                    "@Ref mapping for %s.%s", entity.getClass().getSimpleName(), m.getName()));
        Object value = rs.getObject(valueIdx);
        if (value == null) {
          invokeSetter(entity, m, null);
          continue;
        }
        String labelValue = null;
        if (!ref.label().isBlank()) {
          int labelIdx = columnIndex(rs, ref.label());
          labelValue = labelIdx > 0 ? rs.getString(labelIdx) : null;
        }
        var fkValue = new RefValue(labelValue, Pair.of(ref.value(), value));
        invokeSetter(entity, m, fkValue);

        // In case of RefValue, continue over to the next method.
        continue;
      }

      var pkName = WithSql.getPrimaryKey(foreignType).orElseThrow();
      String columnName = WithSql.columnName(m, entity.getClass()).orElse(pkName);
      int columnIdx =
          requireColumnIndex(
              rs,
              columnName,
              String.format(
                  "@Ref mapping for %s.%s", entity.getClass().getSimpleName(), m.getName()));
      var pkValue = rs.getObject(columnIdx);
      if (pkValue == null) {
        invokeSetter(entity, m, null);
        continue;
      }
      var fkInstance = foreignType.getDeclaredConstructor().newInstance();
      ((Persistable) fkInstance).setRefs(Key.of(pkName, pkValue));
      invokeSetter(entity, m, fkInstance);
    }
  }

  private int requireColumnIndex(ResultSet rs, String columnName, String context)
      throws SQLException {
    int columnIdx = columnIndex(rs, columnName);
    if (columnIdx < 0) {
      throw new SQLException(
          String.format("%s: column '%s' not present in result set", context, columnName));
    }
    return columnIdx;
  }

  private void invokeSetter(Persistable entity, Method accessor, Object value) throws SQLException {
    String setterName = WithSql.setterName(accessor);
    try {
      Method setter = WithSql.findSetter(entity.getClass(), accessor);
      setter.invoke(entity, value);
    } catch (NoSuchMethodException ex) {
      throw new SQLException(
          String.format(
              "Setter '%s' for %s.%s not found",
              setterName, entity.getClass().getSimpleName(), accessor.getName()),
          ex);
    } catch (IllegalAccessException | InvocationTargetException ex) {
      throw new SQLException(
          String.format(
              "Failed to invoke setter '%s' for %s.%s: %s",
              setterName, entity.getClass().getSimpleName(), accessor.getName(), ex.getMessage()),
          ex);
    }
  }
}
