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

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import org.viablespark.persistence.Model;
import org.viablespark.persistence.dsl.Named;
import org.viablespark.persistence.dsl.PrimaryKey;

/** A business-shaped row: mixed types, and several columns that are usually null. */
@Named("ge_perf_item")
@PrimaryKey("item_key")
public class Item extends Model {
  private String name;
  private String status;
  private Integer quantity;
  private BigDecimal unitPrice;
  private LocalDate dueDate;
  private LocalDateTime createdAt;
  private Boolean active;
  private String description;
  private String notes;
  private Long approvedBy;
  private LocalDate approvedOn;
  private String externalCode;

  static Item sample(int index) {
    Item item = new Item();
    item.setName("item " + index);
    item.setStatus("OPEN");
    item.setQuantity(index);
    item.setUnitPrice(new BigDecimal("12.50"));
    item.setDueDate(LocalDate.of(2026, 1, 15));
    item.setCreatedAt(LocalDateTime.of(2026, 1, 1, 8, 30));
    item.setActive(true);
    item.setDescription("A description of ordinary length for item " + index);
    return item;
  }

  static Item complete(int index) {
    Item item = sample(index);
    item.setNotes("none");
    item.setApprovedBy(7L);
    item.setApprovedOn(LocalDate.of(2026, 1, 2));
    item.setExternalCode("X-" + index);
    return item;
  }

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  @Named("item_status")
  public String getStatus() {
    return status;
  }

  public void setStatus(String status) {
    this.status = status;
  }

  public Integer getQuantity() {
    return quantity;
  }

  public void setQuantity(Integer quantity) {
    this.quantity = quantity;
  }

  public BigDecimal getUnitPrice() {
    return unitPrice;
  }

  public void setUnitPrice(BigDecimal unitPrice) {
    this.unitPrice = unitPrice;
  }

  public LocalDate getDueDate() {
    return dueDate;
  }

  public void setDueDate(LocalDate dueDate) {
    this.dueDate = dueDate;
  }

  public LocalDateTime getCreatedAt() {
    return createdAt;
  }

  public void setCreatedAt(LocalDateTime createdAt) {
    this.createdAt = createdAt;
  }

  @Named("is_active")
  public Boolean getActive() {
    return active;
  }

  public void setActive(Boolean active) {
    this.active = active;
  }

  public String getDescription() {
    return description;
  }

  public void setDescription(String description) {
    this.description = description;
  }

  public String getNotes() {
    return notes;
  }

  public void setNotes(String notes) {
    this.notes = notes;
  }

  public Long getApprovedBy() {
    return approvedBy;
  }

  public void setApprovedBy(Long approvedBy) {
    this.approvedBy = approvedBy;
  }

  public LocalDate getApprovedOn() {
    return approvedOn;
  }

  public void setApprovedOn(LocalDate approvedOn) {
    this.approvedOn = approvedOn;
  }

  public String getExternalCode() {
    return externalCode;
  }

  public void setExternalCode(String externalCode) {
    this.externalCode = externalCode;
  }
}
