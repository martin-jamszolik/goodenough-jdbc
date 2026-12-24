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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * A bounded page of results together with the total matching row count.
 *
 * @param items rows in this page
 * @param totalCount total number of matching rows across all pages
 * @param limit requested page size
 * @param offset zero-based starting row offset
 * @param <T> element type
 */
public record Page<T>(List<T> items, long totalCount, int limit, int offset) {

  public Page {
    Objects.requireNonNull(items, "Items must not be null");
    if (totalCount < 0) {
      throw new IllegalArgumentException("Total count must be non-negative");
    }
    if (limit <= 0) {
      throw new IllegalArgumentException("Limit must be positive");
    }
    if (offset < 0) {
      throw new IllegalArgumentException("Offset must be non-negative");
    }
    items = Collections.unmodifiableList(new ArrayList<>(items));
  }

  /** Whether more matching rows exist after this page. */
  public boolean hasNext() {
    return (long) offset + items.size() < totalCount;
  }

  /** Whether a previous page exists before this offset. */
  public boolean hasPrevious() {
    return offset > 0;
  }

  /** Total number of pages of size {@link #limit}, or {@code 0} when {@link #totalCount} is 0. */
  public long totalPages() {
    return totalCount == 0 ? 0 : (totalCount + limit - 1) / limit;
  }

  /** Whether this page contains no items. */
  public boolean isEmpty() {
    return items.isEmpty();
  }
}
