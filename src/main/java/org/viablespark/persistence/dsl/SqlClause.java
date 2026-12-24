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

import java.util.Arrays;
import java.util.Objects;

public final class SqlClause {

  private final String clause;
  private final Object[] values;

  public SqlClause(String clause, Object[] values) {
    this.clause = clause;
    this.values = values != null ? values : new Object[] {};
  }

  public String clause() {
    return clause;
  }

  public Object[] values() {
    return values;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) return true;
    if (!(o instanceof SqlClause)) return false;
    SqlClause that = (SqlClause) o;
    return Objects.equals(clause, that.clause) && Arrays.equals(values, that.values);
  }

  @Override
  public int hashCode() {
    int result = Objects.hash(clause);
    result = 31 * result + Arrays.hashCode(values);
    return result;
  }

  @Override
  public String toString() {
    return "SqlClause[clause=" + clause + ", values=" + Arrays.toString(values) + "]";
  }
}
