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
import org.viablespark.persistence.Pair;

/**
 * Opt-in Jackson mix-in for {@link org.viablespark.persistence.RefValue}. Replaces the numeric-only
 * JavaBean {@code getRef()}/{@code setRef(...)} binding with the type-neutral {@code
 * reference()}/{@code setReference(...)} methods under the same {@code "ref"} JSON property name so
 * integral, String, and serialized UUID foreign keys round-trip without {@code
 * MismatchedInputException}.
 *
 * <p>Note: JSON has no native UUID type, so a serialized {@code UUID} deserializes back as a {@code
 * String} inside {@code RefValue}. Parse it with {@code UUID.fromString(ref.asString())} when a
 * {@code UUID} instance is required.
 *
 * <p>Has no effect unless explicitly registered:
 *
 * <pre>{@code
 * // Jackson 2 (Spring Boot 3):
 * objectMapper.addMixIn(RefValue.class, RefValueJsonMixIn.class);
 *
 * // Jackson 3 (Spring Boot 4):
 * JsonMapper.builder().addMixIn(RefValue.class, RefValueJsonMixIn.class).build();
 * }</pre>
 */
public interface RefValueJsonMixIn {

  /**
   * Disables the numeric-only {@code getRef()} getter during JSON serialization.
   *
   * @return never called by Jackson
   */
  @JsonIgnore
  Pair<String, Long> getRef();

  /**
   * Disables the numeric-only {@code setRef(...)} setter during JSON deserialization.
   *
   * @param ref never called by Jackson
   */
  @JsonIgnore
  void setRef(Pair<String, Long> ref);

  /**
   * Exposes the type-neutral foreign-key reference as {@code "ref"}.
   *
   * @return foreign-key reference pair
   */
  @JsonProperty("ref")
  Pair<String, Object> reference();

  /**
   * Restores the type-neutral foreign-key reference from {@code "ref"}.
   *
   * @param ref foreign-key reference pair
   */
  @JsonProperty("ref")
  void setReference(Pair<String, ?> ref);
}
