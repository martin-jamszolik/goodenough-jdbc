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

import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Arrays;
import org.springframework.jdbc.core.SqlTypeValue;
import org.springframework.jdbc.core.StatementCreatorUtils;

/**
 * An SQL {@code NULL} argument that costs no network round trip on MariaDB. Spring asks the driver
 * for the parameter type of an untyped null, which MariaDB Connector/J answers by preparing the
 * statement on the server. MariaDB ignores the type, so it is not worth asking for. Other drivers
 * keep the binding Spring chooses for them.
 */
final class BoundNull implements SqlTypeValue {

  private Boolean mariaDb;

  /**
   * Returns arguments that bind like the originals, copying only when there is a null. Use one
   * instance per statement: it asks for the driver once.
   */
  Object[] replaceIn(Object[] arguments) {
    Object[] bound = arguments;
    for (int i = 0; i < arguments.length; i++) {
      if (arguments[i] == null) {
        if (bound == arguments) {
          bound = Arrays.copyOf(arguments, arguments.length, Object[].class);
        }
        bound[i] = this;
      }
    }
    return bound;
  }

  static Object[] replaceNulls(Object[] arguments) {
    return new BoundNull().replaceIn(arguments);
  }

  static boolean isMariaDb(DatabaseMetaData metaData) throws SQLException {
    String driver = metaData.getDriverName();
    return driver != null && driver.startsWith("MariaDB");
  }

  @Override
  public void setTypeValue(PreparedStatement ps, int index, int sqlType, String typeName)
      throws SQLException {
    if (mariaDb == null) {
      mariaDb = isMariaDb(ps.getConnection().getMetaData());
    }
    if (mariaDb) {
      ps.setNull(index, Types.NULL);
    } else {
      StatementCreatorUtils.setParameterValue(ps, index, TYPE_UNKNOWN, null);
    }
  }

  @Override
  public String toString() {
    return "null";
  }
}
