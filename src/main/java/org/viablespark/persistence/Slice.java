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
 * A bounded slice of results fetched in one query without computing a total row count.
 *
 * @param items rows in this slice (at most {@code limit})
 * @param limit requested slice size
 * @param hasNext whether at least one additional matching row exists beyond this slice
 * @param <T> element type
 */
public record Slice<T>(List<T> items, int limit, boolean hasNext) {

  public Slice {
    Objects.requireNonNull(items, "Items must not be null");
    if (limit <= 0) {
      throw new IllegalArgumentException("Limit must be positive");
    }
    items = Collections.unmodifiableList(new ArrayList<>(items));
  }

  /** Whether this slice contains no items. */
  public boolean isEmpty() {
    return items.isEmpty();
  }
}
