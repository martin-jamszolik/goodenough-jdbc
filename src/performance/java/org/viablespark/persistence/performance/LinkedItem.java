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

package org.viablespark.persistence.performance;

import org.viablespark.persistence.Model;
import org.viablespark.persistence.dsl.PrimaryKey;
import org.viablespark.persistence.dsl.Ref;

/** An item with two foreign keys. */
public class LinkedItem extends Item {
  private Owner owner;
  private Owner buyer;

  @Ref("owner_key")
  public Owner getOwner() {
    return owner;
  }

  public void setOwner(Owner owner) {
    this.owner = owner;
  }

  @Ref("buyer_key")
  public Owner getBuyer() {
    return buyer;
  }

  public void setBuyer(Owner buyer) {
    this.buyer = buyer;
  }

  static Owner reference(long key) {
    Owner owner = new Owner();
    owner.setRefs(org.viablespark.persistence.Key.of("id", key));
    return owner;
  }

  @PrimaryKey("id")
  public static class Owner extends Model {}
}
