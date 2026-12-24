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

import static org.junit.jupiter.api.Assertions.*;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class RefValueTest {

  @Test
  void getValue() {
    var value = new RefValue("Test", Pair.of("t_key", 1L));
    assertEquals(value.getValue(), "Test");
  }

  @Test
  void setValue() {
    var value = new RefValue("SetTest", Pair.of("t_key", 1L));
    assertEquals(value.getValue(), "SetTest");
    value.setValue("anotherTest");
    assertEquals(value.getValue(), "anotherTest");
  }

  @Test
  void getRef() {
    var value = new RefValue("SetTest", Pair.of("t_key", 1L));
    assertEquals(value.getRef(), Pair.of("t_key", 1L));
  }

  @Test
  void setRef() {
    var value = new RefValue();
    value.setRef(Pair.of("t_key", 1L));
    assertEquals(value.getRef(), Pair.of("t_key", 1L));
  }

  @Test
  void testEqualsWithSameInstance() {
    var value = new RefValue("SetTest", Pair.of("t_key", 1L));
    assertEquals(value, value);
  }

  @Test
  void testEqualsWithNull() {
    var value = new RefValue("SetTest", Pair.of("t_key", 1L));
    assertNotEquals(null, value);
  }

  @Test
  void testEqualsWithDifferentClass() {
    var value = new RefValue("SetTest", Pair.of("t_key", 1L));
    assertNotEquals("SomeStringObject", value);
    assertNotEquals(value, new Object());
  }

  @Test
  void testEqualsWithSameValues() {
    var value1 = new RefValue("SetTest", Pair.of("t_key", 1L));
    var value2 = new RefValue("SetTest", Pair.of("t_key", 1L));
    assertEquals(value1, value2);
  }

  @Test
  void testEqualsWithDifferentValues() {
    var value1 = new RefValue("SetTest", Pair.of("t_key", 1L));
    var value3 = new RefValue("SetTestValue3", Pair.of("t_key", 3L));
    assertNotEquals(value1, value3);
  }

  @Test
  void testEqualsWithDifferentValueButSameRef() {
    var value1 = new RefValue("SetTest", Pair.of("t_key", 1L));
    var value4 = new RefValue("DifferentValue", Pair.of("t_key", 1L));
    assertNotEquals(value1, value4);
  }

  @Test
  void testEqualsWithDifferentRefButSameValue() {
    var value1 = new RefValue("SetTest", Pair.of("t_key", 1L));
    var value5 = new RefValue("SetTest", Pair.of("different_key", 2L));
    assertNotEquals(value1, value5);
  }

  @Test
  void testHashCodeWithSameValues() {
    var value1 = new RefValue("SetTest", Pair.of("t_key", 1L));
    var value2 = new RefValue("SetTest", Pair.of("t_key", 1L));
    assertEquals(value1.hashCode(), value2.hashCode());
  }

  @Test
  void testHashCodeWithDifferentValues() {
    var value1 = new RefValue("SetTest", Pair.of("t_key", 1L));
    var value3 = new RefValue("SetTestValue3", Pair.of("t_key", 3L));
    assertNotEquals(value1.hashCode(), value3.hashCode());
  }

  @Test
  void ofIdAndTypedAccessorsWorkWithoutRepeatingColumnName() {
    var numeric = RefValue.ofId(42, "OSHA 10");
    assertEquals(42L, numeric.asLong());
    assertEquals("OSHA 10", numeric.getValue());
    assertEquals("RefValue{id=42, label=OSHA 10}", numeric.toString());
    IllegalArgumentException uuidMismatch =
        assertThrows(IllegalArgumentException.class, numeric::asUuid);
    assertTrue(uuidMismatch.getMessage().contains("Reference value contains"));

    // Column-free RefValue equals DB-loaded RefValue carrying the column name
    var loaded = RefValue.of("OSHA 10", "cert_id", 42L);
    assertEquals(numeric, loaded);
    assertEquals(numeric.hashCode(), loaded.hashCode());

    UUID uuid = UUID.randomUUID();
    var uuidRef = RefValue.ofId(uuid);
    assertEquals(uuid, uuidRef.asUuid());
    assertNull(uuidRef.getValue());
    assertThrows(IllegalArgumentException.class, uuidRef::asLong);

    var stringRef = RefValue.ofId("code-1");
    assertEquals("code-1", stringRef.asString());

    var empty = RefValue.ofId(null);
    assertNull(empty.getRef());
    assertNull(empty.asLong());
    assertNull(empty.asUuid());
    assertNull(empty.asString());
    assertEquals(new RefValue(), empty);
    assertEquals(new RefValue().hashCode(), empty.hashCode());
  }

  @Test
  void pairHashCodeIncludesValue() {
    var first = Pair.of("k", 1L);
    var second = Pair.of("k", 2L);
    assertNotEquals(first, second);
    assertNotEquals(first.hashCode(), second.hashCode());
  }
}
