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

package org.viablespark.persistence.dsl;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class SqlQuery {

  private enum Mode {
    RAW,
    COMPOSED
  }

  private static final Pattern WHERE = Pattern.compile("WHERE\\b", Pattern.CASE_INSENSITIVE);
  private static final Pattern TRAILING_CLAUSE =
      Pattern.compile("(GROUP\\s+BY|HAVING|ORDER\\s+BY|LIMIT)\\b", Pattern.CASE_INSENSITIVE);
  private static final Pattern DESCENDING =
      Pattern.compile("\\bDESC(\\s+NULLS\\s+\\w+)?\\s*$", Pattern.CASE_INSENSITIVE);
  private static final Pattern DISJUNCTION =
      Pattern.compile("\\b(OR|XOR)\\b|\\|\\|", Pattern.CASE_INSENSITIVE);

  private final Mode mode;
  private final String rawSql;
  private final Object[] rawValues;
  private Kind kind;

  private String selectClause;
  private final List<SqlClause> bodyClauses;
  private final List<SqlClause> scopeClauses = new ArrayList<>();
  private final List<WhereClause> whereClauses;
  private final List<String> groupExpressions = new ArrayList<>();
  private final List<SqlClause> havingClauses = new ArrayList<>();
  private final List<OrderBy> orderClauses;
  private Integer limit;
  private Integer offset;
  private String primaryKeyName;

  public SqlQuery() {
    this.mode = Mode.COMPOSED;
    this.rawSql = null;
    this.rawValues = new Object[0];
    this.kind = Kind.FRAGMENT;
    this.bodyClauses = new ArrayList<>();
    this.whereClauses = new ArrayList<>();
    this.orderClauses = new ArrayList<>();
  }

  private SqlQuery(String sql, Object[] values, Kind kind) {
    this.mode = Mode.RAW;
    this.rawSql = Objects.requireNonNull(sql, "SQL must not be null");
    this.rawValues = values != null ? values.clone() : new Object[0];
    this.kind = Objects.requireNonNull(kind, "Query kind must not be null");
    this.bodyClauses = new ArrayList<>();
    this.whereClauses = new ArrayList<>();
    this.orderClauses = new ArrayList<>();
  }

  private SqlQuery(SqlQuery source) {
    this.mode = source.mode;
    this.rawSql = source.rawSql;
    this.rawValues = source.rawValues.clone();
    this.kind = source.kind;
    this.selectClause = source.selectClause;
    this.bodyClauses = new ArrayList<>(source.bodyClauses);
    this.scopeClauses.addAll(source.scopeClauses);
    this.whereClauses = new ArrayList<>(source.whereClauses);
    this.groupExpressions.addAll(source.groupExpressions);
    this.havingClauses.addAll(source.havingClauses);
    this.orderClauses = new ArrayList<>(source.orderClauses);
    this.limit = source.limit;
    this.offset = source.offset;
    this.primaryKeyName = source.primaryKeyName;
  }

  public static SqlQuery fragment(String sql, Object... values) {
    return new SqlQuery(sql, values, Kind.FRAGMENT);
  }

  public static SqlQuery statement(String sql, Object... values) {
    return new SqlQuery(sql, values, Kind.STATEMENT);
  }

  public static SqlQuery raw(String sql, Object... values) {
    return new SqlQuery(sql, values, Kind.RAW);
  }

  public SqlQuery clause(String clause, Object... values) {
    ensureComposable();
    bodyClauses.add(new SqlClause(normalize(clause), sanitize(values)));
    return this;
  }

  public SqlQuery select(String select) {
    ensureComposable();
    this.selectClause = normalize(select);
    this.kind = Kind.STATEMENT;
    return this;
  }

  public SqlQuery selectColumns(String... columns) {
    ensureComposable();
    this.selectClause = "SELECT " + joinColumns(columns);
    this.kind = Kind.STATEMENT;
    return this;
  }

  public SqlQuery selectDistinct(String... columns) {
    ensureComposable();
    this.selectClause = "SELECT DISTINCT " + joinColumns(columns);
    this.kind = Kind.STATEMENT;
    return this;
  }

  public SqlQuery from(String tableExpression) {
    clause("FROM " + tableExpression);
    return this;
  }

  public SqlQuery join(String joinExpression) {
    return clause(joinExpression);
  }

  /**
   * Adds a mandatory predicate, such as a tenant filter, that is combined with every other
   * condition using {@code AND}. Unlike {@link #where}, no later {@link #orWhere} can widen it.
   */
  public SqlQuery scope(String fragment, Object... values) {
    ensureComposable();
    scopeClauses.add(new SqlClause(normalize(fragment), sanitize(values)));
    return this;
  }

  public SqlQuery groupBy(String... expressions) {
    ensureComposable();
    groupExpressions.add(joinColumns(expressions));
    return this;
  }

  /** Adds a {@code HAVING} condition; repeated calls are combined using {@code AND}. */
  public SqlQuery having(String fragment, Object... values) {
    ensureComposable();
    havingClauses.add(new SqlClause(normalize(fragment), sanitize(values)));
    return this;
  }

  public SqlQuery where(String fragment, Object... values) {
    ensureComposable();
    if (!whereClauses.isEmpty()) {
      throw new IllegalStateException(
          "where can only be called once; use andWhere, orWhere, or condition");
    }
    whereClauses.add(WhereClause.initial(normalize(fragment), sanitize(values)));
    return this;
  }

  public SqlQuery andWhere(String fragment, Object... values) {
    ensureComposable();
    if (whereClauses.isEmpty() && !scopeClauses.isEmpty()) {
      return where(fragment, values);
    }
    if (whereClauses.isEmpty()) {
      throw new IllegalStateException("andWhere requires at least one preceding where condition");
    }
    whereClauses.add(WhereClause.and(normalize(fragment), sanitize(values)));
    return this;
  }

  /**
   * Appends an {@code OR} condition. As in SQL, {@code AND} binds tighter, so this is an
   * alternative to all preceding {@code where} conditions; use {@link #scope} for filters that must
   * always hold.
   */
  public SqlQuery orWhere(String fragment, Object... values) {
    ensureComposable();
    if (whereClauses.isEmpty()) {
      throw new IllegalStateException("orWhere requires at least one preceding where condition");
    }
    whereClauses.add(WhereClause.or(normalize(fragment), sanitize(values)));
    return this;
  }

  /**
   * Adds a {@code WHERE column IN (?, ...)} predicate. An empty collection produces {@code 1 = 0}
   * so dynamic filters remain valid SQL without returning rows.
   */
  public SqlQuery whereIn(String column, Collection<?> values) {
    ensureComposable();
    if (!whereClauses.isEmpty()) {
      throw new IllegalStateException(
          "whereIn can only be called once; use andWhereIn, orWhereIn, or conditionIn");
    }
    SqlClause clause = buildInClause(column, values);
    whereClauses.add(WhereClause.initial(clause.clause(), clause.values()));
    return this;
  }

  /**
   * Appends an {@code AND column IN (?, ...)} predicate. Requires a preceding {@code where} clause.
   */
  public SqlQuery andWhereIn(String column, Collection<?> values) {
    ensureComposable();
    if (whereClauses.isEmpty() && !scopeClauses.isEmpty()) {
      return whereIn(column, values);
    }
    if (whereClauses.isEmpty()) {
      throw new IllegalStateException("andWhereIn requires at least one preceding where condition");
    }
    SqlClause clause = buildInClause(column, values);
    whereClauses.add(WhereClause.and(clause.clause(), clause.values()));
    return this;
  }

  /**
   * Appends an {@code OR column IN (?, ...)} predicate. Requires a preceding {@code where} clause.
   */
  public SqlQuery orWhereIn(String column, Collection<?> values) {
    ensureComposable();
    if (whereClauses.isEmpty()) {
      throw new IllegalStateException("orWhereIn requires at least one preceding where condition");
    }
    SqlClause clause = buildInClause(column, values);
    whereClauses.add(WhereClause.or(clause.clause(), clause.values()));
    return this;
  }

  /**
   * Adds a {@code column IN (?, ...)} predicate as {@code WHERE} if no predicate exists yet, or as
   * {@code AND} otherwise. Ideal for dynamic filter builders.
   */
  public SqlQuery conditionIn(String column, Collection<?> values) {
    ensureComposable();
    SqlClause clause = buildInClause(column, values);
    whereClauses.add(
        whereClauses.isEmpty()
            ? WhereClause.initial(clause.clause(), clause.values())
            : WhereClause.and(clause.clause(), clause.values()));
    return this;
  }

  public SqlQuery condition(String clause, Object... values) {
    ensureComposable();
    String fragment = normalize(clause);
    whereClauses.add(
        whereClauses.isEmpty()
            ? WhereClause.initial(fragment, sanitize(values))
            : WhereClause.and(fragment, sanitize(values)));
    return this;
  }

  public SqlQuery orderBy(String expression) {
    ensureComposable();
    orderClauses.add(OrderBy.raw(expression));
    return this;
  }

  public SqlQuery orderBy(String column, Direction direction) {
    ensureComposable();
    orderClauses.add(OrderBy.from(column, direction));
    return this;
  }

  public SqlQuery limit(int maxRows) {
    ensureComposable();
    if (maxRows < 0) {
      throw new IllegalArgumentException("Limit must be non-negative");
    }
    this.limit = maxRows;
    return this;
  }

  public SqlQuery offset(int rows) {
    ensureComposable();
    if (rows < 0) {
      throw new IllegalArgumentException("Offset must be non-negative");
    }
    this.offset = rows;
    return this;
  }

  public SqlQuery paginate(int maxRows, int startAt) {
    return limit(maxRows).offset(startAt);
  }

  /** Returns an independent copy of this query so callers can branch filters without mutation. */
  public SqlQuery copy() {
    return new SqlQuery(this);
  }

  /**
   * Returns a copy limited to {@code maxRows}, keeping any {@code OFFSET}. Raw SQL gets the clause
   * appended, so SQL that already has its own {@code LIMIT} fails instead of hiding rows.
   */
  public SqlQuery withLimit(int maxRows) {
    return mode == Mode.RAW ? appended("LIMIT " + maxRows) : copy().limit(maxRows);
  }

  /** Returns a copy with this {@code LIMIT} and {@code OFFSET}, like {@link #withLimit}. */
  public SqlQuery withPaging(int maxRows, int startAt) {
    return mode == Mode.RAW
        ? appended("LIMIT " + maxRows + " OFFSET " + startAt)
        : copy().paginate(maxRows, startAt);
  }

  private SqlQuery appended(String clause) {
    return new SqlQuery(rawSql + "\n" + clause, rawValues, kind);
  }

  /**
   * Returns a copy of this composed query that also sorts by the key columns it does not mention,
   * in the direction of the last sort. Rows that tie would otherwise have no fixed order, so pages
   * could repeat or skip them.
   */
  public SqlQuery withKeyOrder(List<String> keyColumns) {
    ensureComposable();
    SqlQuery copy = copy();
    List<String> sorts = orderClauses.stream().map(OrderBy::render).toList();
    boolean descending = !sorts.isEmpty() && DESCENDING.matcher(sorts.get(sorts.size() - 1)).find();
    for (String column : keyColumns) {
      Pattern mention =
          Pattern.compile("(?<!\\w)" + Pattern.quote(column) + "(?!\\w)", Pattern.CASE_INSENSITIVE);
      if (sorts.stream().noneMatch(sort -> mention.matcher(sort).find())) {
        copy.orderBy(column, descending ? Direction.DESC : Direction.ASC);
      }
    }
    return copy;
  }

  /** Returns a copy of this composed query with {@code LIMIT} and {@code OFFSET} cleared. */
  public SqlQuery withoutPaging() {
    ensureComposable();
    SqlQuery copy = copy();
    copy.limit = null;
    copy.offset = null;
    return copy;
  }

  /**
   * Returns a copy of this composed query with {@code ORDER BY}, {@code LIMIT}, and {@code OFFSET}
   * cleared, suitable for counting matching rows.
   */
  public SqlQuery forCount() {
    ensureComposable();
    SqlQuery copy = copy();
    copy.orderClauses.clear();
    copy.limit = null;
    copy.offset = null;
    return copy;
  }

  public Integer getLimit() {
    return limit;
  }

  public Integer getOffset() {
    return offset;
  }

  /** Whether this query sets {@code LIMIT} or {@code OFFSET}. */
  public boolean hasPaging() {
    return limit != null || offset != null;
  }

  /** Whether this composed query declares {@code GROUP BY} or {@code HAVING}. */
  public boolean hasGrouping() {
    return !groupExpressions.isEmpty() || !havingClauses.isEmpty();
  }

  /**
   * Whether this composed query uses clauses ({@code ORDER BY}, {@code GROUP BY}, {@code HAVING},
   * {@code LIMIT}, or {@code OFFSET}) that make {@code SELECT COUNT(*)} wrong or invalid.
   */
  public boolean hasCountUnsafeClauses() {
    return !orderClauses.isEmpty()
        || hasPaging()
        || hasGrouping()
        || bodyClauses.stream().anyMatch(clause -> startsWith(TRAILING_CLAUSE, clause.clause()));
  }

  public SqlQuery primaryKey(String pkName) {
    ensureComposable();
    this.primaryKeyName = pkName;
    return this;
  }

  public String sql() {
    if (mode == Mode.RAW) {
      return rawSql;
    }

    StringBuilder sqlBuilder = new StringBuilder();
    appendSegment(sqlBuilder, selectClause);
    for (SqlClause clause : bodyClauses) {
      appendSegment(sqlBuilder, clause.clause());
    }
    if (isComposedFilter()) {
      requireNoTrailingClause();
      appendSegment(sqlBuilder, buildWhereClause());
    }
    if (!groupExpressions.isEmpty()) {
      appendSegment(sqlBuilder, "GROUP BY " + String.join(", ", groupExpressions));
    }
    if (!havingClauses.isEmpty()) {
      appendSegment(sqlBuilder, "HAVING " + joinConjunction(havingClauses));
    }
    if (!orderClauses.isEmpty()) {
      String order = orderClauses.stream().map(OrderBy::render).collect(Collectors.joining(", "));
      appendSegment(sqlBuilder, "ORDER BY " + order);
    }
    if (limit != null) {
      appendSegment(sqlBuilder, "LIMIT " + limit);
    }
    if (offset != null) {
      appendSegment(sqlBuilder, "OFFSET " + offset);
    }
    return sqlBuilder.toString().trim();
  }

  public Object[] values() {
    if (mode == Mode.RAW) {
      return enumsToNames(rawValues);
    }

    List<Object> values = new ArrayList<>();
    for (SqlClause clause : bodyClauses) {
      Collections.addAll(values, clause.values());
    }
    for (SqlClause clause : scopeClauses) {
      Collections.addAll(values, clause.values());
    }
    for (WhereClause clause : whereClauses) {
      Collections.addAll(values, clause.values());
    }
    for (SqlClause clause : havingClauses) {
      Collections.addAll(values, clause.values());
    }
    return enumsToNames(values.toArray());
  }

  public String getPrimaryKeyName() {
    return primaryKeyName;
  }

  public Kind kind() {
    return kind;
  }

  public boolean isFragment() {
    return kind == Kind.FRAGMENT || kind == Kind.RAW;
  }

  public boolean isStatement() {
    return kind == Kind.STATEMENT || kind == Kind.RAW;
  }

  /** Whether this query restricts rows with a {@code WHERE} clause. */
  public boolean isFiltered() {
    return mode == Mode.RAW
        ? startsWith(WHERE, rawSql)
        : isComposedFilter()
            || bodyClauses.stream().anyMatch(clause -> startsWith(WHERE, clause.clause()));
  }

  /**
   * Whether this composed query uses clauses that {@code UPDATE} and {@code DELETE} do not support:
   * tables or joins before {@code WHERE}, grouping, or an offset. {@code ORDER BY} and {@code
   * LIMIT} are allowed, because some databases accept them for chunked writes.
   */
  public boolean hasSelectOnlyClauses() {
    return !groupExpressions.isEmpty()
        || !havingClauses.isEmpty()
        || offset != null
        || (!bodyClauses.isEmpty() && !startsWith(WHERE, bodyClauses.get(0).clause()));
  }

  public boolean isRaw() {
    return mode == Mode.RAW;
  }

  private void ensureComposable() {
    if (mode == Mode.RAW) {
      throw new IllegalStateException("Cannot mutate a raw SqlQuery");
    }
  }

  private boolean isComposedFilter() {
    return !scopeClauses.isEmpty() || !whereClauses.isEmpty();
  }

  private void requireNoTrailingClause() {
    for (SqlClause clause : bodyClauses) {
      if (startsWith(TRAILING_CLAUSE, clause.clause())) {
        throw new IllegalStateException(
            "clause(\""
                + clause.clause()
                + "\") would be rendered before WHERE; use groupBy, having, orderBy, or limit");
      }
    }
  }

  private String buildWhereClause() {
    StringBuilder conditions = new StringBuilder();
    for (WhereClause clause : whereClauses) {
      if (conditions.length() == 0) {
        conditions.append(group(clause.fragment(), whereClauses.size() > 1));
      } else {
        conditions
            .append(' ')
            .append(clause.connective())
            .append(' ')
            .append(group(clause.fragment(), true));
      }
    }
    if (scopeClauses.isEmpty()) {
      return "WHERE " + conditions;
    }
    if (whereClauses.isEmpty()) {
      return "WHERE " + joinConjunction(scopeClauses);
    }
    List<SqlClause> all = new ArrayList<>(scopeClauses);
    all.add(new SqlClause(conditions.toString(), new Object[0]));
    return "WHERE " + joinConjunction(all);
  }

  private static String joinConjunction(List<SqlClause> clauses) {
    return clauses.stream()
        .map(clause -> group(clause.clause(), clauses.size() > 1))
        .collect(Collectors.joining(" AND "));
  }

  private static String group(String fragment, boolean combined) {
    String closed = endLineComment(fragment);
    return combined && hasOpenDisjunction(fragment) ? "(" + closed + ")" : closed;
  }

  /**
   * Ends a trailing {@code --} or MySQL {@code #} comment, which would otherwise swallow the SQL
   * rendered after it. A needless line break, after a quoted marker for example, is harmless.
   */
  private static String endLineComment(String fragment) {
    String lastLine = fragment.substring(fragment.lastIndexOf('\n') + 1);
    return lastLine.contains("--") || lastLine.contains("#") ? fragment + "\n" : fragment;
  }

  /**
   * Whether an {@code OR} sits outside parentheses and quotes. Text this scan cannot read reliably
   * counts as open, because redundant parentheses are harmless and missing ones are not.
   */
  private static boolean hasOpenDisjunction(String fragment) {
    if (!DISJUNCTION.matcher(fragment).find()) {
      return false;
    }
    StringBuilder open = new StringBuilder();
    int depth = 0;
    char quote = 0;
    for (char current : fragment.toCharArray()) {
      if (quote != 0) {
        quote = current == quote ? 0 : quote;
      } else if (current == '\'' || current == '"' || current == '`') {
        quote = current;
      } else if (current == '(') {
        depth++;
      } else if (current == ')') {
        depth--;
        open.append(' ');
      } else if (depth == 0) {
        open.append(current);
      }
    }
    boolean unreliable = quote != 0 || depth != 0 || fragment.indexOf('\\') >= 0;
    return unreliable || DISJUNCTION.matcher(open).find();
  }

  private static boolean startsWith(Pattern pattern, String sql) {
    return pattern.matcher(sql.stripLeading()).lookingAt();
  }

  private static Object[] enumsToNames(Object[] values) {
    return Arrays.stream(values).map(WithSql::enumToName).toArray();
  }

  private static void appendSegment(StringBuilder builder, String segment) {
    if (segment == null || segment.isBlank()) {
      return;
    }
    if (builder.length() > 0 && !Character.isWhitespace(builder.charAt(builder.length() - 1))) {
      builder.append(' ');
    }
    builder.append(endLineComment(segment.trim()));
  }

  private static Object[] sanitize(Object... values) {
    if (values == null) {
      return new Object[0];
    }
    return values;
  }

  private static String joinColumns(String... columns) {
    if (columns == null || columns.length == 0) {
      throw new IllegalArgumentException("At least one column must be specified");
    }
    return Arrays.stream(columns)
        .map(
            column -> {
              if (column == null || column.isBlank()) {
                throw new IllegalArgumentException("Select columns must not be blank");
              }
              return endLineComment(column.trim());
            })
        .collect(Collectors.joining(", "));
  }

  private static SqlClause buildInClause(String column, Collection<?> values) {
    String normalizedColumn = normalize(column);
    if (normalizedColumn.isEmpty()) {
      throw new IllegalArgumentException("Column must not be blank");
    }
    Objects.requireNonNull(values, "IN values must not be null");
    if (values.isEmpty()) {
      return new SqlClause("1 = 0", new Object[0]);
    }
    String placeholders = String.join(", ", Collections.nCopies(values.size(), "?"));
    return new SqlClause(normalizedColumn + " IN (" + placeholders + ")", values.toArray());
  }

  private static String normalize(String fragment) {
    if (fragment == null) {
      throw new IllegalArgumentException("Clause must not be null");
    }
    return fragment.trim();
  }

  public enum Direction {
    ASC,
    DESC
  }

  public enum Kind {
    FRAGMENT,
    STATEMENT,
    RAW
  }

  private record WhereClause(String connective, String fragment, Object[] values) {
    static WhereClause initial(String fragment, Object[] values) {
      return new WhereClause(null, fragment, values);
    }

    static WhereClause and(String fragment, Object[] values) {
      return new WhereClause("AND", fragment, values);
    }

    static WhereClause or(String fragment, Object[] values) {
      return new WhereClause("OR", fragment, values);
    }
  }

  private record OrderBy(String expression, Direction direction) {
    private OrderBy(String expression, Direction direction) {
      this.expression = endLineComment(expression.trim());
      this.direction = direction;
    }

    static OrderBy raw(String expression) {
      return new OrderBy(expression, null);
    }

    static OrderBy from(String column, Direction direction) {
      return new OrderBy(column, direction == null ? Direction.ASC : direction);
    }

    String render() {
      if (direction == null) {
        return expression;
      }
      return expression + " " + direction.name().toLowerCase();
    }
  }
}
