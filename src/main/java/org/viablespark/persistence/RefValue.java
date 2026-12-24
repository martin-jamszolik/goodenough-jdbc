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

import java.io.Serializable;
import java.util.Objects;
import java.util.UUID;

public class RefValue implements Serializable {
  private static final long serialVersionUID = 1L;
  private String value;
  private Pair<String, Object> ref;

  public RefValue() {}

  public RefValue(String value, Pair<String, ?> ref) {
    this.value = value;
    setReference(ref);
  }

  public static RefValue of(String value, String column, Object referenceValue) {
    return new RefValue(value, Pair.of(column, referenceValue));
  }

  /**
   * Creates a reference carrying only the foreign-key value. The persistence column comes from the
   * entity's {@code @Ref(value = "...")} annotation.
   */
  public static RefValue ofId(Object referenceValue) {
    return ofId(referenceValue, null);
  }

  /**
   * Creates a reference carrying the foreign-key value and an optional display label, without
   * repeating the persistence column name declared by {@code @Ref(value = "...")}.
   */
  public static RefValue ofId(Object referenceValue, String label) {
    return referenceValue == null
        ? new RefValue(label, null)
        : new RefValue(label, Pair.of(null, referenceValue));
  }

  public String getValue() {
    return value;
  }

  public void setValue(String value) {
    this.value = value;
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  public Pair<String, Long> getRef() {
    if (ref == null) {
      return null;
    }
    return (Pair) ref;
  }

  public void setRef(Pair<String, Long> ref) {
    setReference(ref);
  }

  public Pair<String, Object> reference() {
    return ref == null ? null : Pair.of(ref.getKey(), ref.getValue());
  }

  public void setReference(Pair<String, ?> ref) {
    if (ref == null) {
      this.ref = null;
      return;
    }
    Key normalized = Key.of(ref.getKey(), ref.getValue());
    this.ref = Pair.of(ref.getKey(), normalized.value(ref.getKey()));
  }

  public Object referenceValue() {
    return ref == null ? null : ref.getValue();
  }

  public <T> T referenceValue(Class<T> type) {
    Objects.requireNonNull(type, "Target type must not be null");
    Object id = referenceValue();
    if (id == null) {
      return null;
    }
    if (!type.isInstance(id)) {
      throw new IllegalArgumentException(
          "Reference value contains " + id.getClass().getName() + ", not " + type.getName());
    }
    return type.cast(id);
  }

  /** Returns the foreign-key value as a {@link Long}, or {@code null} if unset. */
  public Long asLong() {
    return referenceValue(Long.class);
  }

  /** Returns the foreign-key value as a {@link UUID}, or {@code null} if unset. */
  public UUID asUuid() {
    return referenceValue(UUID.class);
  }

  /** Returns the foreign-key value as a {@link String}, or {@code null} if unset. */
  public String asString() {
    return referenceValue(String.class);
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) return true;
    if (o == null || getClass() != o.getClass()) return false;
    RefValue refValue = (RefValue) o;
    return Objects.equals(value, refValue.value)
        && Objects.equals(referenceValue(), refValue.referenceValue());
  }

  @Override
  public int hashCode() {
    return Objects.hash(value, referenceValue());
  }

  @Override
  public String toString() {
    return "RefValue{id=" + referenceValue() + ", label=" + value + '}';
  }
}
