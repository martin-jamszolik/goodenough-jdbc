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

package org.viablespark.persistence.jackson;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Collection;
import org.viablespark.persistence.Pair;

/**
 * Opt-in Jackson mix-in for {@link org.viablespark.persistence.Key}. Replaces the numeric-only
 * JavaBean {@code getKeys()}/{@code setKeys(...)} binding with the type-neutral {@code
 * parts()}/{@code setParts(...)} methods under the same {@code "keys"} JSON property name so
 * integral, String, composite, and serialized UUID keys round-trip without {@code
 * MismatchedInputException}.
 *
 * <p>Note: JSON has no native UUID type, so a serialized {@code UUID} deserializes back as a {@code
 * String} inside {@code Key}. Parse it with {@code UUID.fromString(key.value(name, String.class))}
 * when a {@code UUID} instance is required.
 *
 * <p>Has no effect unless explicitly registered:
 *
 * <pre>{@code
 * // Jackson 2 (Spring Boot 3):
 * objectMapper.addMixIn(Key.class, KeyJsonMixIn.class);
 *
 * // Jackson 3 (Spring Boot 4):
 * JsonMapper.builder().addMixIn(Key.class, KeyJsonMixIn.class).build();
 * }</pre>
 */
public interface KeyJsonMixIn {

  /**
   * Disables the numeric-only {@code getKeys()} getter during JSON serialization.
   *
   * @return never called by Jackson
   */
  @JsonIgnore
  Collection<Pair<String, Long>> getKeys();

  /**
   * Disables the numeric-only {@code setKeys(...)} setter during JSON deserialization.
   *
   * @param parts never called by Jackson
   */
  @JsonIgnore
  void setKeys(Collection<Pair<String, Long>> parts);

  /**
   * Exposes type-neutral key parts as {@code "keys"}.
   *
   * @return key parts
   */
  @JsonProperty("keys")
  Collection<Pair<String, Object>> parts();

  /**
   * Restores type-neutral key parts from {@code "keys"}.
   *
   * @param parts key parts to populate
   */
  @JsonProperty("keys")
  void setParts(Collection<? extends Pair<String, ?>> parts);
}
