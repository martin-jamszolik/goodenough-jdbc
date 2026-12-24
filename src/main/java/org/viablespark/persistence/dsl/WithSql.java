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

package org.viablespark.persistence.dsl;

import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.util.ClassUtils;
import org.viablespark.persistence.Key;
import org.viablespark.persistence.Pair;
import org.viablespark.persistence.Persistable;
import org.viablespark.persistence.RefValue;

public final class WithSql {

  private static final ClassValue<List<Method>> PERSISTENT_GETTERS =
      new ClassValue<>() {
        @Override
        protected List<Method> computeValue(Class<?> type) {
          return discoverPersistentGetters(type);
        }
      };
  private static final ClassValue<List<String>> PRIMARY_KEYS =
      new ClassValue<>() {
        @Override
        protected List<String> computeValue(Class<?> type) {
          return discoverPrimaryKeys(type);
        }
      };
  private static final ClassValue<String> ENTITY_NAMES =
      new ClassValue<>() {
        @Override
        protected String computeValue(Class<?> type) {
          return discoverEntityName(type);
        }
      };

  private static final ClassValue<Optional<Method>> VERSION_GETTERS =
      new ClassValue<>() {
        @Override
        protected Optional<Method> computeValue(Class<?> type) {
          return discoverVersionGetter(type);
        }
      };
  private static final ClassValue<List<Method>> WRITABLE_GETTERS =
      new ClassValue<>() {
        @Override
        protected List<Method> computeValue(Class<?> type) {
          return discoverWritableGetters(type);
        }
      };
  private static final ClassValue<List<Method>> INSERTABLE_GETTERS =
      new ClassValue<>() {
        @Override
        protected List<Method> computeValue(Class<?> type) {
          return discoverOperationGetters(type, true);
        }
      };
  private static final ClassValue<List<Method>> UPDATABLE_GETTERS =
      new ClassValue<>() {
        @Override
        protected List<Method> computeValue(Class<?> type) {
          return discoverOperationGetters(type, false);
        }
      };
  private static final ClassValue<List<String>> SELECT_COLUMNS =
      new ClassValue<>() {
        @Override
        protected List<String> computeValue(Class<?> type) {
          return discoverSelectColumns(type);
        }
      };
  private static final ClassValue<String> KEYED_SELECT_CLAUSE =
      new ClassValue<>() {
        @Override
        protected String computeValue(Class<?> type) {
          return createSelectClause(type, getPrimaryKeys(type));
        }
      };
  private static final ClassValue<Map<Method, Optional<String>>> COLUMN_NAMES =
      new ClassValue<>() {
        @Override
        protected Map<Method, Optional<String>> computeValue(Class<?> type) {
          return new ConcurrentHashMap<>();
        }
      };
  private static final ClassValue<Map<AnnotationKey, Optional<Annotation>>> ANNOTATIONS =
      new ClassValue<>() {
        @Override
        protected Map<AnnotationKey, Optional<Annotation>> computeValue(Class<?> type) {
          return new ConcurrentHashMap<>();
        }
      };

  private record AnnotationKey(Method method, Class<? extends Annotation> annotation) {}

  private static final Pattern IDENTIFIER =
      Pattern.compile("[\\p{L}_][\\p{L}\\p{N}_$#]*|\"[^\"]+\"|`[^`]+`|\\[[^\\[\\]]+]");

  public WithSql() {}

  public static String getSelectClause(Class<?> cls, String... customFields) {
    List<String> leading =
        customFields == null
            ? List.of()
            : Arrays.stream(customFields)
                .filter(field -> field != null && !field.isBlank())
                .toList();
    return leading.equals(getPrimaryKeys(cls))
        ? KEYED_SELECT_CLAUSE.get(cls)
        : createSelectClause(cls, leading);
  }

  private static String createSelectClause(Class<?> cls, List<String> leading) {
    Set<String> columns = new LinkedHashSet<>(leading);
    columns.addAll(SELECT_COLUMNS.get(cls));
    if (columns.isEmpty()) {
      throw new IllegalArgumentException("No selectable properties found for " + cls.getName());
    }
    return String.join(",", columns);
  }

  private static List<String> discoverSelectColumns(Class<?> cls) {
    return persistentGetters(cls).stream()
        .filter(method -> getAnnotation(method, cls, Skip.class).isEmpty())
        .filter(method -> !isCollectionLike(method.getReturnType()))
        .filter(method -> !method.getReturnType().equals(Key.class))
        .map(method -> deriveNameForSelectClause(method, cls))
        .flatMap(Optional::stream)
        .toList();
  }

  public static SqlClause getUpdateClause(Persistable entity) throws SQLException {
    requireUnambiguousReferences(entity.getClass());
    List<Method> methods = new ArrayList<>();
    for (Method method : operationGetters(entity.getClass(), false)) {
      if (!isUnsetKeyProperty(method, entity)) {
        methods.add(method);
      }
    }
    return createUpdateClause(entity, methods);
  }

  /** Builds an update from Java property names, never from caller-supplied SQL identifiers. */
  public static SqlClause getUpdateClause(Persistable entity, String... properties)
      throws SQLException {
    Class<?> cls = entity.getClass();
    validateKey(cls, entity.getRefs());
    if (properties == null || properties.length == 0) {
      throw new IllegalArgumentException("An update requires a nonempty property selection");
    }
    List<String> keyColumns = entity.getRefs().parts().stream().map(Pair::getKey).toList();
    return createUpdateClause(entity, selectUpdatable(cls, Arrays.asList(properties), keyColumns));
  }

  /**
   * Builds the {@code SET} clause of a multi-row update from Java property names. References and
   * enums are converted like entity properties; a mapped {@link Version} is incremented.
   */
  public static SqlClause getSetClause(Class<?> cls, Map<String, ?> values) {
    if (values == null || values.isEmpty()) {
      throw new IllegalArgumentException("An update requires a nonempty property selection");
    }
    List<Method> selected = selectUpdatable(cls, values.keySet(), List.of());
    List<String> assignments = new ArrayList<>();
    List<Object> answers = new ArrayList<>();
    for (Method method : selected) {
      assignments.add(columnName(method, cls).orElseThrow() + "=?");
      answers.add(toColumnValue(values.get(propertyName(method))));
    }
    versionColumn(cls).ifPresent(column -> assignments.add(column + "=" + column + "+1"));
    return new SqlClause("SET " + String.join(",", assignments), answers.toArray());
  }

  private static List<Method> selectUpdatable(
      Class<?> cls, Collection<String> properties, List<String> keyColumns) {
    Map<String, Method> eligible = new LinkedHashMap<>();
    for (Method method : operationGetters(cls, false)) {
      Optional<String> column = columnName(method, cls);
      if (column.isPresent()
          && getPrimaryKeys(cls).stream().noneMatch(column.orElseThrow()::equalsIgnoreCase)
          && keyColumns.stream().noneMatch(column.orElseThrow()::equalsIgnoreCase)) {
        eligible.put(propertyName(method), method);
      }
    }
    Set<String> seen = new LinkedHashSet<>();
    List<Method> selected = new ArrayList<>();
    for (String property : properties) {
      if (property == null || property.isBlank() || !eligible.containsKey(property)) {
        throw new IllegalArgumentException("Not an updatable non-key property: " + property);
      }
      if (!seen.add(property)) {
        throw new IllegalArgumentException("Duplicate update property: " + property);
      }
      selected.add(eligible.get(property));
    }
    return selected;
  }

  private static SqlClause createUpdateClause(Persistable entity, List<Method> methods)
      throws SQLException {
    try {
      StringBuilder sql = new StringBuilder("SET ");
      List<Object> answers = new ArrayList<>(methods.size() + entity.getRefs().count());
      for (Method method : methods) {
        Optional<String> derivedName = columnName(method, entity.getClass());
        if (derivedName.isPresent()) {
          sql.append(derivedName.orElseThrow()).append("=?,");
          answers.add(deriveValue(method, entity));
        }
      }
      if (answers.isEmpty()) {
        throw new IllegalArgumentException(
            "No updatable properties found for " + entity.getClass().getName());
      }
      Optional<String> versionColumn = versionColumn(entity.getClass());
      if (versionColumn.isPresent()) {
        sql.append(versionColumn.orElseThrow()).append("=?,");
        answers.add(requireVersion(entity) + 1);
      }
      sql.deleteCharAt(sql.length() - 1);
      validateKey(entity.getClass(), entity.getRefs());
      appendKeyPredicate(sql, answers, entity.getRefs());
      if (versionColumn.isPresent()) {
        sql.append(" AND ").append(versionColumn.orElseThrow()).append("=?");
        answers.add(requireVersion(entity));
      }
      return new SqlClause(sql.toString(), answers.toArray());
    } catch (Exception ex) {
      throw new SQLException("Failed to create an update SQL clause", ex);
    }
  }

  public static SqlClause getInsertClause(Persistable entity) throws SQLException {
    requireUnambiguousReferences(entity.getClass());
    try {
      List<Method> methods = operationGetters(entity.getClass(), true);
      List<String> columnNames = new ArrayList<>(methods.size());
      List<Object> answers = new ArrayList<>(methods.size());
      for (Method method : methods) {
        Optional<String> derivedName = columnName(method, entity.getClass());
        if (derivedName.isPresent()) {
          columnNames.add(derivedName.orElseThrow());
          Object value = deriveValue(method, entity);
          answers.add(value == null && isVersion(method, entity.getClass()) ? 0L : value);
        }
      }
      if (columnNames.isEmpty()) {
        throw new IllegalArgumentException(
            "No insertable properties found for " + entity.getClass().getName());
      }
      String placeholders =
          String.join(",", java.util.Collections.nCopies(columnNames.size(), "?"));
      String sql = "(" + String.join(",", columnNames) + ") VALUES (" + placeholders + ")";
      return new SqlClause(sql, answers.toArray());
    } catch (Exception ex) {
      throw new SQLException("Failed to create an insert SQL clause", ex);
    }
  }

  /** Derives an assigned/composite insertion key from insert-eligible mapped properties. */
  public static Key getEntityKey(Persistable entity) throws Exception {
    List<String> primaryKeys = getPrimaryKeys(entity.getClass());
    if (primaryKeys.isEmpty()) {
      return Key.None;
    }

    Map<String, Object> valuesByColumn = new LinkedHashMap<>();
    for (Method method : operationGetters(entity.getClass(), true)) {
      Optional<String> column = columnName(method, entity.getClass());
      if (column.isPresent()) {
        valuesByColumn.put(column.orElseThrow(), deriveValue(method, entity));
      }
    }

    Key key = new Key();
    for (String primaryKey : primaryKeys) {
      Object value = valuesByColumn.get(primaryKey);
      if (value != null) {
        key.add(primaryKey, value);
      }
    }
    return key;
  }

  private static List<Method> writableGetters(Class<?> cls) {
    return WRITABLE_GETTERS.get(cls);
  }

  private static List<Method> discoverWritableGetters(Class<?> cls) {
    return persistentGetters(cls).stream()
        .filter(method -> getAnnotation(method, cls, Skip.class).isEmpty())
        .filter(method -> !isCollectionLike(method.getReturnType()))
        .filter(method -> !method.getReturnType().equals(Key.class))
        .filter(
            method ->
                !method.getReturnType().equals(RefValue.class)
                    || validRefValue(method, cls).isPresent())
        .toList();
  }

  private static List<Method> operationGetters(Class<?> cls, boolean insert) {
    return (insert ? INSERTABLE_GETTERS : UPDATABLE_GETTERS).get(cls);
  }

  private static List<Method> discoverOperationGetters(Class<?> cls, boolean insert) {
    return writableGetters(cls).stream()
        .filter(
            method ->
                getAnnotation(method, cls, Write.class)
                    .map(write -> insert ? write.insertable() : write.updatable())
                    .orElse(true))
        .filter(method -> insert || !isVersion(method, cls))
        .toList();
  }

  /**
   * Resolves the column behind a mapped accessor; empty when an annotation leaves it blank. This is
   * the single source of column names for generated SQL, row mapping, and schema validation.
   */
  public static Optional<String> columnName(Method method, Class<?> entityClass) {
    Map<Method, Optional<String>> cached = COLUMN_NAMES.get(entityClass);
    Optional<String> column = cached.get(method);
    if (column == null) {
      column = resolveColumnName(method, entityClass);
      cached.put(method, column);
    }
    return column;
  }

  private static Optional<String> resolveColumnName(Method method, Class<?> entityClass) {
    Optional<Named> named = getAnnotation(method, entityClass, Named.class);
    Optional<Ref> ref = getAnnotation(method, entityClass, Ref.class);
    Optional<PrimaryKey> primaryKey = getAnnotation(method, entityClass, PrimaryKey.class);

    if (method.getReturnType().equals(RefValue.class)) {
      return validRefValue(method, entityClass).map(Ref::value);
    }
    if (primaryKey.isPresent()) {
      return blankToEmpty(primaryKey.orElseThrow().value());
    }
    if (named.isPresent()) {
      return blankToEmpty(named.orElseThrow().value());
    }
    if (ref.isPresent()) {
      return referenceColumn(method, entityClass, ref.orElseThrow());
    }
    return Optional.of(camelToSnake(propertyName(method)));
  }

  private static Optional<String> referenceColumn(Method method, Class<?> entityClass, Ref ref) {
    String property = entityClass.getName() + "." + method.getName();
    if (!Persistable.class.isAssignableFrom(method.getReturnType())) {
      throw new IllegalArgumentException(
          "@Ref property " + property + " must return Persistable or RefValue");
    }
    List<String> referencedKeys = getPrimaryKeys(method.getReturnType());
    if (referencedKeys.size() > 1) {
      throw new IllegalArgumentException(
          "@Ref property "
              + property
              + " targets a composite key; map its columns as separate properties");
    }
    if (!ref.value().isBlank()) {
      return Optional.of(ref.value());
    }
    Optional<String> column = referencedKeys.stream().findFirst();
    List<String> ownKeys = getPrimaryKeys(entityClass);
    if (column.isPresent()
        && ownKeys.size() == 1
        && ownKeys.get(0).equalsIgnoreCase(column.orElseThrow())) {
      throw new IllegalArgumentException(
          String.format(
              "@Ref property %s defaults to column '%s', which is also the primary key of %s. "
                  + "Name the foreign-key column explicitly, for example @Ref @Named(\"%s_%s\")",
              property,
              column.orElseThrow(),
              entityClass.getSimpleName(),
              camelToSnake(propertyName(method)),
              column.orElseThrow()));
    }
    return column;
  }

  private static void requireUnambiguousReferences(Class<?> cls) {
    writableGetters(cls).stream()
        .filter(method -> getAnnotation(method, cls, Ref.class).isPresent())
        .forEach(method -> columnName(method, cls));
  }

  private static Object deriveValue(Method method, Persistable entity) throws Exception {
    Optional<Ref> ref = getAnnotation(method, entity.getClass(), Ref.class);
    if (!method.canAccess(entity)) {
      method.trySetAccessible();
    }
    Object value = method.invoke(entity);
    return ref.isEmpty() && !(value instanceof Enum<?>) ? value : toColumnValue(value);
  }

  private static Object toColumnValue(Object value) {
    if (value instanceof RefValue reference) {
      return reference.referenceValue();
    }
    if (value instanceof Persistable referenced) {
      Key refs = referenced.getRefs();
      return refs == null || refs.count() == 0 ? null : refs.primary().getValue();
    }
    return enumToName(value);
  }

  static Object enumToName(Object value) {
    return value instanceof Enum<?> constant ? constant.name() : value;
  }

  /** Whether the entity type declares a {@link Version} property. */
  public static boolean isVersioned(Class<?> cls) {
    return VERSION_GETTERS.get(cls).isPresent();
  }

  /** Resolves the {@link Version} column, if the entity type declares one. */
  public static Optional<String> versionColumn(Class<?> cls) {
    return VERSION_GETTERS.get(cls).flatMap(method -> columnName(method, cls));
  }

  /** Returns the version an update or delete must match; the entity must carry a loaded one. */
  public static long requireVersion(Persistable entity) {
    Object version = readProperty(VERSION_GETTERS.get(entity.getClass()).orElseThrow(), entity);
    if (version == null) {
      throw new IllegalArgumentException(
          entity.getClass().getName() + " has no version; load it before updating or deleting");
    }
    return ((Number) version).longValue();
  }

  /** Advances the in-memory version after a successful update. */
  public static void incrementVersion(Persistable entity) {
    if (isVersioned(entity.getClass())) {
      writeProperty(
          VERSION_GETTERS.get(entity.getClass()).orElseThrow(), entity, requireVersion(entity) + 1);
    }
  }

  /**
   * Copies the generated key and initial version of an inserted row to mapped properties that are
   * still null. Values set by the caller are never overwritten.
   */
  public static void applyInsertedState(Persistable entity, Key key) {
    Class<?> cls = entity.getClass();
    for (Method method : writableGetters(cls)) {
      if (getAnnotation(method, cls, Ref.class).isPresent()
          || key.parts().stream()
              .noneMatch(
                  part ->
                      columnName(method, cls).filter(part.getKey()::equalsIgnoreCase).isPresent())
          || readProperty(method, entity) != null) {
        continue;
      }
      columnName(method, cls)
          .flatMap(
              column ->
                  key.parts().stream()
                      .filter(part -> part.getKey().equalsIgnoreCase(column))
                      .findFirst())
          .ifPresent(part -> writeProperty(method, entity, part.getValue()));
    }
    operationGetters(cls, true).stream()
        .filter(method -> isVersion(method, cls) && readProperty(method, entity) == null)
        .forEach(method -> writeProperty(method, entity, 0L));
  }

  private static boolean isVersion(Method method, Class<?> cls) {
    return VERSION_GETTERS.get(cls).filter(method::equals).isPresent();
  }

  private static Optional<Method> discoverVersionGetter(Class<?> cls) {
    List<Method> versions =
        writableGetters(cls).stream()
            .filter(method -> getAnnotation(method, cls, Version.class).isPresent())
            .toList();
    if (versions.isEmpty()) {
      return Optional.empty();
    }
    Method version = versions.get(0);
    Class<?> type = ClassUtils.resolvePrimitiveIfNecessary(version.getReturnType());
    boolean integral = type == Long.class || type == Integer.class || type == Short.class;
    if (versions.size() > 1 || !integral || columnName(version, cls).isEmpty()) {
      throw new IllegalArgumentException(
          cls.getName() + " must map at most one @Version property, of type long, int, or short");
    }
    try {
      findSetter(cls, version);
    } catch (NoSuchMethodException ex) {
      throw new IllegalArgumentException(
          "@Version property " + cls.getName() + "." + version.getName() + " needs a setter", ex);
    }
    return Optional.of(version);
  }

  /** A null mapped key on an identified entity is unset, never a request to null the key column. */
  private static boolean isUnsetKeyProperty(Method method, Persistable entity) {
    Class<?> cls = entity.getClass();
    return columnName(method, cls)
            .filter(column -> getPrimaryKeys(cls).stream().anyMatch(column::equalsIgnoreCase))
            .isPresent()
        && readProperty(method, entity) == null;
  }

  private static Object readProperty(Method getter, Persistable entity) {
    try {
      getter.trySetAccessible();
      return getter.invoke(entity);
    } catch (ReflectiveOperationException ex) {
      throw new IllegalStateException("Failed to read " + getter, ex);
    }
  }

  private static void writeProperty(Method getter, Persistable entity, Object value) {
    try {
      Method setter = findSetter(entity.getClass(), getter);
      setter.trySetAccessible();
      setter.invoke(
          entity,
          DefaultConversionService.getSharedInstance()
              .convert(value, ClassUtils.resolvePrimitiveIfNecessary(getter.getReturnType())));
    } catch (NoSuchMethodException ex) {
      // The property is read-only, so refs stays the only carrier of this value.
      return;
    } catch (ReflectiveOperationException ex) {
      throw new IllegalStateException("Failed to write through " + getter, ex);
    }
  }

  private static Optional<String> deriveNameForSelectClause(Method method, Class<?> cls) {
    if (getAnnotation(method, cls, Ref.class).isPresent()
        && !method.getReturnType().equals(RefValue.class)
        && !Persistable.class.isAssignableFrom(method.getReturnType())) {
      // Unmappable, so not selected; writes and SchemaValidator report the misconfiguration.
      return Optional.empty();
    }
    Optional<String> column = columnName(method, cls);
    boolean key = getAnnotation(method, cls, PrimaryKey.class).isPresent();
    boolean named = getAnnotation(method, cls, Named.class).isPresent();
    boolean reference = getAnnotation(method, cls, Ref.class).isPresent();
    boolean aliased = key || (named && !reference);
    return aliased && !method.getReturnType().equals(RefValue.class)
        ? column.map(value -> value + " as \"" + camelToSnake(propertyName(method)) + "\"")
        : column;
  }

  private static Optional<Ref> validRefValue(Method method, Class<?> cls) {
    return getAnnotation(method, cls, Ref.class)
        .filter(ref -> ref.value() != null && !ref.value().isBlank());
  }

  private static void appendKeyPredicate(StringBuilder sql, List<Object> values, Key key) {
    if (key == null || key.count() == 0) {
      throw new IllegalArgumentException("An update requires at least one key column");
    }
    sql.append(" WHERE ");
    boolean first = true;
    for (Pair<String, Object> part : key.parts()) {
      if (!first) {
        sql.append(" AND ");
      }
      sql.append(part.getKey()).append("=?");
      values.add(part.getValue());
      first = false;
    }
  }

  /** Rejects incomplete or unrelated keys before a repository mutation can execute. */
  public static void validateKey(Class<?> entityClass, Key key) {
    if (key == null || key.count() == 0) {
      throw new IllegalArgumentException("A repository key must contain at least one column");
    }
    List<String> declared = getPrimaryKeys(entityClass);
    if (declared.isEmpty()) {
      key.parts().forEach(part -> requireIdentifier(entityClass, part.getKey()));
      return;
    }
    List<String> supplied = key.parts().stream().map(Pair::getKey).toList();
    boolean matches =
        declared.size() == supplied.size()
            && declared.stream()
                .allMatch(expected -> supplied.stream().anyMatch(expected::equalsIgnoreCase));
    if (!matches) {
      throw new IllegalArgumentException(
          "Key for " + entityClass.getName() + " must contain exactly " + declared);
    }
    if (key.parts().stream().anyMatch(part -> part.getValue() == null)) {
      throw new IllegalArgumentException("Key for " + entityClass.getName() + " contains null");
    }
  }

  /** Undeclared key names reach SQL text, and may come from deserialized input. */
  private static void requireIdentifier(Class<?> entityClass, String column) {
    if (column == null || !IDENTIFIER.matcher(column).matches()) {
      throw new IllegalArgumentException(
          "Key for " + entityClass.getName() + " has an invalid column name; declare @PrimaryKey");
    }
  }

  /** Returns mapped accessors from the complete entity hierarchy, with child overrides winning. */
  public static List<Method> persistentGetters(Class<?> cls) {
    return PERSISTENT_GETTERS.get(cls);
  }

  private static List<Method> discoverPersistentGetters(Class<?> cls) {
    Map<String, Method> methodsByProperty = new LinkedHashMap<>();
    for (Class<?> current = cls;
        current != null && current != Object.class;
        current = current.getSuperclass()) {
      Arrays.stream(current.getDeclaredMethods())
          .filter(WithSql::isGetter)
          .sorted(Comparator.comparing(Method::getName))
          .forEach(method -> methodsByProperty.putIfAbsent(propertyName(method), method));
    }
    return methodsByProperty.values().stream()
        .sorted(Comparator.comparing(Method::getName))
        .toList();
  }

  private static boolean isGetter(Method method) {
    if (!Modifier.isPublic(method.getModifiers())
        || Modifier.isStatic(method.getModifiers())
        || method.isBridge()
        || method.isSynthetic()
        || method.getParameterCount() != 0
        || method.getReturnType().equals(void.class)) {
      return false;
    }
    if (method.getName().startsWith("get") && method.getName().length() > 3) {
      return true;
    }
    return method.getName().startsWith("is")
        && method.getName().length() > 2
        && (method.getReturnType().equals(boolean.class)
            || method.getReturnType().equals(Boolean.class));
  }

  public static String propertyName(Method method) {
    int prefixLength = method.getName().startsWith("is") ? 2 : 3;
    String name = method.getName().substring(prefixLength);
    if (name.length() > 1
        && Character.isUpperCase(name.charAt(0))
        && Character.isUpperCase(name.charAt(1))) {
      return name;
    }
    return Character.toLowerCase(name.charAt(0)) + name.substring(1);
  }

  public static String setterName(Method getter) {
    String property = propertyName(getter);
    return "set" + Character.toUpperCase(property.charAt(0)) + property.substring(1);
  }

  public static Method findSetter(Class<?> cls, Method getter) throws NoSuchMethodException {
    return cls.getMethod(setterName(getter), getter.getReturnType());
  }

  public static <T extends Annotation> Optional<T> getAnnotation(
      Method method, Class<?> cls, Class<T> annotation) {
    Map<AnnotationKey, Optional<Annotation>> cached = ANNOTATIONS.get(cls);
    AnnotationKey key = new AnnotationKey(method, annotation);
    Optional<Annotation> found = cached.get(key);
    if (found == null) {
      found = discoverAnnotation(method, cls, annotation).map(Annotation.class::cast);
      cached.put(key, found);
    }
    return found.map(annotation::cast);
  }

  private static <T extends Annotation> Optional<T> discoverAnnotation(
      Method method, Class<?> cls, Class<T> annotation) {
    String fieldName = propertyName(method);
    for (Class<?> current = cls;
        current != null && current != Object.class;
        current = current.getSuperclass()) {
      try {
        Method candidate = current.getDeclaredMethod(method.getName(), method.getParameterTypes());
        if (candidate.isAnnotationPresent(annotation)) {
          return Optional.of(candidate.getAnnotation(annotation));
        }
      } catch (NoSuchMethodException ignored) {
        // The accessor may be inherited without an override.
      }
      try {
        Field field = current.getDeclaredField(fieldName);
        if (field.isAnnotationPresent(annotation)) {
          return Optional.of(field.getAnnotation(annotation));
        }
      } catch (NoSuchFieldException ignored) {
        // The property may be declared by another class in the hierarchy.
      }
    }
    return Optional.empty();
  }

  /** Resolves the nearest primary-key declaration; repeated annotations define key order. */
  public static List<String> getPrimaryKeys(Class<?> cls) {
    return PRIMARY_KEYS.get(cls);
  }

  private static List<String> discoverPrimaryKeys(Class<?> cls) {
    for (Class<?> current = cls;
        current != null && current != Object.class;
        current = current.getSuperclass()) {
      List<String> declared =
          Arrays.stream(current.getDeclaredAnnotationsByType(PrimaryKey.class))
              .map(PrimaryKey::value)
              .filter(value -> value != null && !value.isBlank())
              .toList();
      if (!declared.isEmpty()) {
        return declared;
      }
    }

    List<String> propertyKeys = new ArrayList<>();
    for (Method method : persistentGetters(cls)) {
      getAnnotation(method, cls, PrimaryKey.class)
          .map(PrimaryKey::value)
          .filter(value -> !value.isBlank())
          .ifPresent(propertyKeys::add);
    }
    return List.copyOf(propertyKeys);
  }

  public static Optional<String> getPrimaryKey(Class<?> cls) {
    return getPrimaryKeys(cls).stream().findFirst();
  }

  /** Resolves the nearest table annotation while still mapping all inherited properties. */
  public static String getEntityName(Class<?> cls) {
    return ENTITY_NAMES.get(cls);
  }

  private static String discoverEntityName(Class<?> cls) {
    for (Class<?> current = cls;
        current != null && current != Object.class;
        current = current.getSuperclass()) {
      Named named = current.getDeclaredAnnotation(Named.class);
      if (named != null && named.value() != null && !named.value().isBlank()) {
        return named.value();
      }
    }
    return camelToSnake(cls.getSimpleName());
  }

  public static boolean isCollectionLike(Class<?> type) {
    return type != null && Collection.class.isAssignableFrom(type);
  }

  private static Optional<String> blankToEmpty(String value) {
    return value == null || value.isBlank() ? Optional.empty() : Optional.of(value);
  }

  private static String camelToSnake(String value) {
    return value.replaceAll("([a-z])([A-Z]+)", "$1_$2").toLowerCase();
  }
}
