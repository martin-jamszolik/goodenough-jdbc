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

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.RowMapper;

public class ProposalMapper implements RowMapper<Proposal> {

  private final Map<Key, Contractor> store = new LinkedHashMap<>();

  @Override
  public Proposal mapRow(ResultSet rs, int rowNum) throws SQLException {
    var pr = new Proposal();
    pr.setRefs(Key.of("pr_key", rs.getLong("pr_key")));
    pr.setDistance(rs.getInt("dist"));
    pr.setPropName(rs.getString("proposal_name"));
    if (rs.getObject("sc_key") != null) {
      long scKey = rs.getLong("sc_key");
      String contact = rs.getString("contact");
      String fax = rs.getString("fax");
      String email = rs.getString("email");
      String phone1 = rs.getString("phone1");
      var contractor =
          store.computeIfAbsent(
              Key.of("sc_key", scKey),
              sc -> {
                var ct = new Contractor("sc_key", scKey);
                ct.setContact(contact);
                ct.setFax(fax);
                ct.setEmail(email);
                ct.setPhone1(phone1);
                return ct;
              });
      pr.setContractor(contractor);
    }
    return pr;
  }

  public Map<Key, Contractor> getContractors() {
    return store;
  }
}
