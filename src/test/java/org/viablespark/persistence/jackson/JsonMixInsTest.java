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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.viablespark.persistence.Key;
import org.viablespark.persistence.Model;
import org.viablespark.persistence.Persistable;
import org.viablespark.persistence.RefValue;
import org.viablespark.persistence.dsl.PrimaryKey;
import org.viablespark.persistence.dsl.Ref;
import tools.jackson.databind.json.JsonMapper;

class JsonMixInsTest {

  @PrimaryKey("id")
  static class Customer extends Model {
    private String name;

    @Ref(value = "org_id", label = "org_name")
    private RefValue organization;

    public String getName() {
      return name;
    }

    public void setName(String name) {
      this.name = name;
    }

    public RefValue getOrganization() {
      return organization;
    }

    public void setOrganization(RefValue organization) {
      this.organization = organization;
    }
  }

  private ObjectMapper jackson2OptIn() {
    return new ObjectMapper()
        .addMixIn(Persistable.class, PersistableJsonMixIn.class)
        .addMixIn(Key.class, KeyJsonMixIn.class)
        .addMixIn(RefValue.class, RefValueJsonMixIn.class);
  }

  private JsonMapper jackson3OptIn() {
    return JsonMapper.builder()
        .addMixIn(Persistable.class, PersistableJsonMixIn.class)
        .addMixIn(Key.class, KeyJsonMixIn.class)
        .addMixIn(RefValue.class, RefValueJsonMixIn.class)
        .build();
  }

  @Test
  void defaultJackson2LeavesExistingBehaviorUntouched() throws Exception {
    ObjectMapper mapper = new ObjectMapper();

    Customer numeric = new Customer();
    numeric.setRefs(Key.of("id", 42L));
    numeric.setName("Acme");

    JsonNode node = mapper.readTree(mapper.writeValueAsString(numeric));
    assertTrue(node.has("new"));
    assertTrue(node.has("identifier"));
    assertTrue(node.has("id"));
    assertTrue(node.has("refs"));

    // Without the opt-in mix-ins, UUID/String keys still fail serialization via getId().
    Customer stringKeyed = new Customer();
    stringKeyed.setRefs(Key.of("id", "cust-1"));
    assertThrows(JsonMappingException.class, () -> mapper.writeValueAsString(stringKeyed));

    // Without RefValueJsonMixIn, non-numeric RefValue fails both serialization and deserialization.
    RefValue stringRef = RefValue.of("Org", "org_id", "org-abc");
    assertThrows(JsonMappingException.class, () -> mapper.writeValueAsString(stringRef));
    assertThrows(
        MismatchedInputException.class,
        () ->
            mapper.readValue(
                "{\"value\":\"Org\",\"ref\":{\"key\":\"org_id\",\"value\":\"org-abc\"}}",
                RefValue.class));
  }

  @Test
  void jackson2OptInMixInsRoundTripNumericStringUuidCompositeAndRefValue() throws Exception {
    ObjectMapper mapper = jackson2OptIn();

    Customer original = new Customer();
    original.setRefs(Key.of("id", 42L));
    original.setName("Acme");
    original.setOrganization(RefValue.of("North", "org_id", "org-abc"));

    String json = mapper.writeValueAsString(original);
    JsonNode node = mapper.readTree(json);
    assertFalse(node.has("new"));
    assertFalse(node.has("identifier"));
    assertFalse(node.has("id"));
    assertTrue(node.has("refs"));
    assertEquals("Acme", node.get("name").asText());

    Customer restored = mapper.readValue(json, Customer.class);
    assertFalse(restored.isNew());
    assertEquals(42L, restored.getRefs().value("id", Long.class));
    assertEquals("Acme", restored.getName());
    assertEquals("org-abc", restored.getOrganization().asString());
    assertEquals("North", restored.getOrganization().getValue());

    UUID uuid = UUID.randomUUID();
    Customer uuidCustomer = new Customer();
    uuidCustomer.setRefs(Key.of("id", uuid));
    uuidCustomer.setOrganization(RefValue.ofId(uuid, "UUID Org"));
    Customer restoredUuid =
        mapper.readValue(mapper.writeValueAsString(uuidCustomer), Customer.class);
    assertEquals(uuid, UUID.fromString(restoredUuid.getRefs().value("id", String.class)));
    assertEquals(uuid, UUID.fromString(restoredUuid.getOrganization().asString()));

    Key composite = Key.of("tenant", "t1").add("seq", 7L);
    Key restoredComposite = mapper.readValue(mapper.writeValueAsString(composite), Key.class);
    assertEquals("t1", restoredComposite.value("tenant", String.class));
    assertEquals(7L, restoredComposite.value("seq", Long.class));
  }

  @Test
  void jackson3OptInMixInsRoundTripNumericStringUuidCompositeAndRefValue() {
    JsonMapper mapper = jackson3OptIn();

    Customer original = new Customer();
    original.setRefs(Key.of("id", 42L));
    original.setName("Acme");
    original.setOrganization(RefValue.of("North", "org_id", "org-abc"));

    String json = mapper.writeValueAsString(original);
    tools.jackson.databind.JsonNode node = mapper.readTree(json);
    assertFalse(node.has("new"));
    assertFalse(node.has("identifier"));
    assertFalse(node.has("id"));
    assertTrue(node.has("refs"));

    Customer restored = mapper.readValue(json, Customer.class);
    assertFalse(restored.isNew());
    assertEquals(42L, restored.getRefs().value("id", Long.class));
    assertEquals("org-abc", restored.getOrganization().asString());
    assertEquals("North", restored.getOrganization().getValue());

    UUID uuid = UUID.randomUUID();
    Customer uuidCustomer = new Customer();
    uuidCustomer.setRefs(Key.of("id", uuid));
    uuidCustomer.setOrganization(RefValue.ofId(uuid, "UUID Org"));
    Customer restoredUuid =
        mapper.readValue(mapper.writeValueAsString(uuidCustomer), Customer.class);
    assertEquals(uuid, UUID.fromString(restoredUuid.getRefs().value("id", String.class)));
    assertEquals(uuid, UUID.fromString(restoredUuid.getOrganization().asString()));

    Key composite = Key.of("tenant", "t1").add("seq", 7L);
    Key restoredComposite = mapper.readValue(mapper.writeValueAsString(composite), Key.class);
    assertEquals("t1", restoredComposite.value("tenant", String.class));
    assertEquals(7L, restoredComposite.value("seq", Long.class));
  }
}
