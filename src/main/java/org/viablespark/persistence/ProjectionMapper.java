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
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.SimpleTypeConverter;
import org.springframework.core.MethodParameter;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.core.convert.support.DefaultConversionService;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.SingleColumnRowMapper;
import org.springframework.jdbc.support.JdbcUtils;
import org.springframework.util.ClassUtils;
import org.springframework.util.StringUtils;

/**
 * Maps rows to types populated only through their constructor, such as records and immutable Kotlin
 * data classes, with the naming and conversion rules of {@link DataClassRowMapper}. Spring searches
 * for the columns again on every row, and each {@code snake_case} column costs it a caught
 * exception; this mapper resolves them on the first row. Create one per query.
 */
final class ProjectionMapper<T> implements RowMapper<T> {

  private static final ClassValue<Plan<?>> PLANS =
      new ClassValue<>() {
        @Override
        protected Plan<?> computeValue(Class<?> type) {
          return plan(type);
        }
      };

  /** Either Spring's reusable mapper, or what this mapper needs to call the constructor. */
  private record Plan<T>(
      RowMapper<T> springMapper, Constructor<T> constructor, List<Parameter> parameters) {}

  private record Parameter(String name, TypeDescriptor descriptor, boolean simple) {}

  private final Constructor<T> constructor;
  private final List<Parameter> parameters;
  private final SimpleTypeConverter converter = new SimpleTypeConverter();
  private int[] columns;

  private ProjectionMapper(Plan<T> plan) {
    this.constructor = plan.constructor();
    this.parameters = plan.parameters();
    this.converter.setConversionService(DefaultConversionService.getSharedInstance());
  }

  /** Returns a mapper for one query; Spring's own mapper handles simple types and mutable beans. */
  @SuppressWarnings("unchecked")
  static <T> RowMapper<T> of(Class<T> type) {
    Plan<T> plan = (Plan<T>) PLANS.get(type);
    return plan.springMapper() != null ? plan.springMapper() : new ProjectionMapper<>(plan);
  }

  private static <T> Plan<T> plan(Class<T> type) {
    if (BeanUtils.isSimpleProperty(type)) {
      return new Plan<>(SingleColumnRowMapper.newInstance(type), null, List.of());
    }
    Constructor<T> constructor = BeanUtils.getResolvableConstructor(type);
    List<Parameter> parameters = parameters(type, constructor);
    return parameters.isEmpty()
        ? new Plan<>(DataClassRowMapper.newInstance(type), null, List.of())
        : new Plan<>(null, constructor, parameters);
  }

  /** Empty when the type also has setters outside its constructor, or no constructor arguments. */
  private static List<Parameter> parameters(Class<?> type, Constructor<?> constructor) {
    if (constructor.getParameterCount() == 0) {
      return List.of();
    }
    String[] names = BeanUtils.getParameterNames(constructor);
    List<String> covered =
        Arrays.stream(names).map(name -> "set" + StringUtils.capitalize(name)).toList();
    boolean otherSetters =
        Arrays.stream(type.getMethods())
            .filter(method -> method.getName().startsWith("set") && method.getParameterCount() == 1)
            .anyMatch(method -> !covered.contains(method.getName()));
    if (otherSetters) {
      return List.of();
    }
    Parameter[] parameters = new Parameter[names.length];
    for (int i = 0; i < names.length; i++) {
      TypeDescriptor descriptor = new TypeDescriptor(new MethodParameter(constructor, i));
      parameters[i] =
          new Parameter(names[i], descriptor, BeanUtils.isSimpleProperty(descriptor.getType()));
    }
    return List.of(parameters);
  }

  @Override
  public T mapRow(ResultSet rs, int rowNum) throws SQLException {
    if (columns == null) {
      columns = findColumns(rs);
    }
    Object[] arguments = new Object[columns.length];
    for (int i = 0; i < arguments.length; i++) {
      Parameter parameter = parameters.get(i);
      Class<?> type = parameter.descriptor().getType();
      Object value = JdbcUtils.getResultSetValue(rs, columns[i], type);
      arguments[i] =
          parameter.simple() && value != null && ClassUtils.isAssignableValue(type, value)
              ? value
              : converter.convertIfNecessary(value, type, parameter.descriptor());
    }
    return BeanUtils.instantiateClass(constructor, arguments);
  }

  private int[] findColumns(ResultSet rs) throws SQLException {
    ResultSetMetaData metaData = rs.getMetaData();
    Map<String, Integer> positions = new HashMap<>();
    for (int i = 1; i <= metaData.getColumnCount(); i++) {
      positions.putIfAbsent(JdbcUtils.lookupColumnName(metaData, i).toLowerCase(Locale.US), i);
    }
    int[] found = new int[parameters.size()];
    for (int i = 0; i < found.length; i++) {
      String name = parameters.get(i).name();
      String underscored = JdbcUtils.convertPropertyNameToUnderscoreName(name);
      Integer position = positions.get(name.toLowerCase(Locale.US));
      if (position == null) {
        position = positions.get(underscored);
      }
      found[i] = position != null ? position : rs.findColumn(underscored);
    }
    return found;
  }
}
