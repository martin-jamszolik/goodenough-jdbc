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

/**
 * Opt-in Jackson mix-in for {@link org.viablespark.persistence.Persistable} entities. Keeps {@code
 * refs} intact so entities can round-trip back to {@code save()}, while ignoring derived properties
 * ({@code isNew}, {@code identifier}) and {@code id} (which throws {@link IllegalStateException}
 * for UUID and String keys).
 *
 * <p>Note: Because Jackson applies interface mix-ins to subclasses, registering this mix-in on
 * {@code Persistable.class} also ignores {@code getId()}/{@code setId(...)} on entities that
 * override {@code Persistable.getId()} with their own domain field. Prefer distinct column property
 * names (e.g., {@code empId}) or register a subclass-specific mix-in if you need {@code id}
 * exposed.
 *
 * <p>Has no effect unless explicitly registered:
 *
 * <pre>{@code
 * // Jackson 2 (Spring Boot 3):
 * objectMapper.addMixIn(Persistable.class, PersistableJsonMixIn.class);
 *
 * // Jackson 3 (Spring Boot 4):
 * JsonMapper.builder().addMixIn(Persistable.class, PersistableJsonMixIn.class).build();
 * }</pre>
 */
public interface PersistableJsonMixIn {

  /**
   * Hides the derived {@code isNew()} flag from JSON.
   *
   * @return never called by Jackson
   */
  @JsonIgnore
  boolean isNew();

  /**
   * Hides the derived {@code getIdentifier()} accessor from JSON.
   *
   * @return never called by Jackson
   */
  @JsonIgnore
  Object getIdentifier();

  /**
   * Ignores {@code setIdentifier(...)} during JSON deserialization.
   *
   * @param value never called by Jackson
   */
  @JsonIgnore
  void setIdentifier(Object value);

  /**
   * Hides {@code getId()}, which throws {@link IllegalStateException} on UUID and String keys.
   *
   * @return never called by Jackson
   */
  @JsonIgnore
  Long getId();

  /**
   * Ignores {@code setId(...)} during JSON deserialization.
   *
   * @param value never called by Jackson
   */
  @JsonIgnore
  void setId(Long value);
}
