/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to you under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.calcite.adapter.mongodb;

import org.apache.calcite.plan.RelOptCluster;
import org.apache.calcite.plan.RelOptCost;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.core.Filter;
import org.apache.calcite.rel.metadata.RelMetadataQuery;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rex.RexBuilder;
import org.apache.calcite.rex.RexCall;
import org.apache.calcite.rex.RexInputRef;
import org.apache.calcite.rex.RexLiteral;
import org.apache.calcite.rex.RexNode;
import org.apache.calcite.rex.RexUtil;
import org.apache.calcite.sql.SqlKind;
import org.apache.calcite.sql.fun.SqlLikeOperator;
import org.apache.calcite.sql.type.SqlTypeName;
import org.apache.calcite.util.JsonBuilder;
import org.apache.calcite.util.Pair;

import com.google.common.collect.HashMultimap;
import com.google.common.collect.Multimap;

import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Implementation of a {@link org.apache.calcite.rel.core.Filter}
 * relational expression in MongoDB.
 */
public class MongoFilter extends Filter implements MongoRel {
  public MongoFilter(
      RelOptCluster cluster,
      RelTraitSet traitSet,
      RelNode child,
      RexNode condition) {
    super(cluster, traitSet, child, condition);
    assert getConvention() == MongoRel.CONVENTION;
    assert getConvention() == child.getConvention();
  }

  @Override public @Nullable RelOptCost computeSelfCost(RelOptPlanner planner,
      RelMetadataQuery mq) {
    return super.computeSelfCost(planner, mq).multiplyBy(0.1);
  }

  @Override public MongoFilter copy(RelTraitSet traitSet, RelNode input,
      RexNode condition) {
    return new MongoFilter(getCluster(), traitSet, input, condition);
  }

  @Override public void implement(Implementor implementor) {
    implementor.visitChild(0, getInput());
    Translator translator =
        new Translator(implementor.rexBuilder,
            MongoRules.mongoFieldNames(getRowType()));
    String match = translator.translateMatch(condition);
    implementor.add(null, match);
  }

  /** Translates {@link RexNode} expressions into MongoDB expression strings. */
  static class Translator {

    /** Characters that have a special meaning in regular expressions and
     * therefore must be escaped in a LIKE pattern. */
    private static final String REGEX_META_CHARACTERS =
        "\\.[]{}()*+-?^$|/";

    /** Thrown when a condition cannot be expressed as a MongoDB query.
     * The whole filter is then evaluated by Calcite instead. */
    static final class CannotTranslate extends RuntimeException {
      static final CannotTranslate INSTANCE = new CannotTranslate();

      private CannotTranslate() {
        super(null, null, false, false);
      }

      @Override public synchronized Throwable fillInStackTrace() {
        return this;
      }
    }

    final JsonBuilder builder = new JsonBuilder();
    private final RexBuilder rexBuilder;
    private final List<String> fieldNames;

    Translator(RexBuilder rexBuilder, List<String> fieldNames) {
      this.rexBuilder = rexBuilder;
      this.fieldNames = fieldNames;
    }

    private String translateMatch(RexNode condition) {
      Map<String, Object> map = builder.map();
      map.put("$match", translateOr(condition));
      return builder.toJsonString(map);
    }

    /** Returns the MongoDB query for a condition, or null if the condition
     * cannot be pushed down to MongoDB. */
    static @Nullable String translateMatchOrNull(RexBuilder rexBuilder,
        List<String> fieldNames, RexNode condition) {
      try {
        return new Translator(rexBuilder, fieldNames).translateMatch(condition);
      } catch (CannotTranslate e) {
        return null;
      }
    }

    private Map<String, Object> translateOr(RexNode condition) {
      final RexNode condition2 =
          RexUtil.expandSearch(rexBuilder, null, condition);

      List<Map<String, Object>> list = new ArrayList<>();
      for (RexNode node : RelOptUtil.disjunctions(condition2)) {
        list.add(translateAnd(node));
      }
      switch (list.size()) {
      case 1:
        return list.get(0);
      default:
        Map<String, Object> map = builder.map();
        map.put("$or", list);
        return map;
      }
    }

    /** Translates a condition that may be an AND of other conditions. Gathers
     * together conditions that apply to the same field. */
    private Map<String, Object> translateAnd(RexNode node0) {
      final Multimap<String, Pair<String, RexLiteral>> multimap =
          HashMultimap.create();
      final Map<String, RexLiteral> eqMap =
          new LinkedHashMap<>();
      final List<Map<String, Object>> orMapList = new ArrayList<>();
      final List<Map<String, Object>> regexMapList = new ArrayList<>();
      for (RexNode node : RelOptUtil.conjunctions(node0)) {
        translateMatch2(node, orMapList, regexMapList, multimap, eqMap);
      }
      Map<String, Object> map = builder.map();
      for (Map.Entry<String, RexLiteral> entry : eqMap.entrySet()) {
        multimap.removeAll(entry.getKey());
        map.put(entry.getKey(), literalValue(entry.getValue()));
      }
      for (Map.Entry<String, Collection<Pair<String, RexLiteral>>> entry
          : multimap.asMap().entrySet()) {
        Map<String, Object> map2 = builder.map();
        for (Pair<String, RexLiteral> s : entry.getValue()) {
          String op = s.left;
          if ("$ne".equals(op))  {
            if (map2.containsKey("$nin")) {
              map2.computeIfPresent("$nin", (k, v) -> {
                ((List<Object>) v).add(literalValue(s.right));
                return v;
              });
            } else if (map2.containsKey(op)) {
              // if two $ne conditions, translate to $nin op
              List<Object> ninList = builder.list();
              ninList.add(map2.remove(op));
              ninList.add(literalValue(s.right));
              map2.put("$nin", ninList);
            } else {
              // only one $ne condition
              map2.put(op, literalValue(s.right));
            }
          } else {
            addPredicate(map2, op, literalValue(s.right));
          }
        }
        map.put(entry.getKey(), map2);
      }
      if (map.isEmpty() && regexMapList.size() == 1) {
        map = regexMapList.get(0);
      } else if (!regexMapList.isEmpty()) {
        if (!map.isEmpty()) {
          regexMapList.add(map);
        }
        map = builder.map();
        map.put("$and", regexMapList);
      }
      if (!orMapList.isEmpty()) {
        Map<String, Object> andMap = builder.map();
        if (!map.isEmpty()) {
          orMapList.add(map);
        }
        andMap.put("$and", orMapList);
        return andMap;
      }
      return map;
    }

    private static void addPredicate(Map<String, Object> map, String op, Object v) {
      if (map.containsKey(op) && stronger(op, map.get(op), v)) {
        return;
      }
      map.put(op, v);
    }

    /** Returns whether {@code v0} is a stronger value for operator {@code key}
     * than {@code v1}.
     *
     * <p>For example, {@code stronger("$lt", 100, 200)} returns true, because
     * "&lt; 100" is a more powerful condition than "&lt; 200".
     */
    private static boolean stronger(String key, Object v0, Object v1) {
      if (key.equals("$lt") || key.equals("$lte")) {
        if (v0 instanceof Number && v1 instanceof Number) {
          return ((Number) v0).doubleValue() < ((Number) v1).doubleValue();
        }
        if (v0 instanceof String && v1 instanceof String) {
          return v0.toString().compareTo(v1.toString()) < 0;
        }
      }
      if (key.equals("$gt") || key.equals("$gte")) {
        return stronger("$lt", v1, v0);
      }
      return false;
    }

    private static Object literalValue(RexLiteral literal) {
      return literal.getValue2();
    }

    private Void translateMatch2(RexNode node, List<Map<String, Object>> orMapList,
        List<Map<String, Object>> regexMapList,
        Multimap<String, Pair<String, RexLiteral>> multimap,
        Map<String, RexLiteral> eqMap) {
      switch (node.getKind()) {
      case EQUALS:
        return translateBinary(null, null, (RexCall) node, multimap, eqMap);
      case LESS_THAN:
        return translateBinary("$lt", "$gt", (RexCall) node, multimap, eqMap);
      case LESS_THAN_OR_EQUAL:
        return translateBinary("$lte", "$gte", (RexCall) node, multimap, eqMap);
      case NOT_EQUALS:
        return translateBinary("$ne", "$ne", (RexCall) node, multimap, eqMap);
      case GREATER_THAN:
        return translateBinary("$gt", "$lt", (RexCall) node, multimap, eqMap);
      case GREATER_THAN_OR_EQUAL:
        return translateBinary("$gte", "$lte", (RexCall) node, multimap, eqMap);
      case OR:
        return translateOrAddToList(node, orMapList);
      case IS_NOT_NULL:
        return translateUnary("$ne", (RexCall) node, multimap, eqMap);
      case IS_NULL:
        return translateUnary("$eq", (RexCall) node, multimap, eqMap);
      case LIKE:
        return translateLike((RexCall) node, false, regexMapList);
      case NOT:
        return translateNot((RexCall) node, regexMapList);
      default:
        throw CannotTranslate.INSTANCE;
      }
    }

    private Void translateOrAddToList(RexNode node, List<Map<String, Object>> orMapList) {
      Map<String, Object> or = translateOr(node);
      orMapList.add(or);
      return null;
    }

    /** Translates {@code NOT x}. Only {@code NOT (x LIKE ...)}, i.e. SQL
    * {@code NOT LIKE}, can be pushed down. */
    private Void translateNot(RexCall call, List<Map<String, Object>> regexMapList) {
      final RexNode operand = call.getOperands().get(0);
      if (operand.getKind() == SqlKind.LIKE) {
        return translateLike((RexCall) operand, true, regexMapList);
      }
      throw CannotTranslate.INSTANCE;
    }

    /** Translates {@code x LIKE pattern [ESCAPE escape]} to
    * {@code {x: {$regex: pattern}}} (wrapped in {@code $not} for
    * {@code NOT LIKE}), which is later combined with {@code $and}. */
    private Void translateLike(RexCall call, boolean negated,
        List<Map<String, Object>> regexMapList) {
      final SqlLikeOperator operator = (SqlLikeOperator) call.getOperator();
      final List<RexNode> operands = call.getOperands();
      final RexNode patternNode = operands.get(1);
      if (!(patternNode instanceof RexLiteral)) {
        throw CannotTranslate.INSTANCE;
      }
      final RexLiteral patternLiteral = (RexLiteral) patternNode;
      final Object value = patternLiteral.getValue2();
      if (!(value instanceof String)) {
        throw CannotTranslate.INSTANCE;
      }
      final Character escape;
      if (operands.size() > 2) {
        final RexNode escapeNode = operands.get(2);
        if (!(escapeNode instanceof RexLiteral)) {
          throw CannotTranslate.INSTANCE;
        }
        final Object escapeValue = ((RexLiteral) escapeNode).getValue2();
        if (escapeValue == null) {
          escape = null;
        } else if (escapeValue instanceof Character
            || escapeValue instanceof String && ((String) escapeValue).length() == 1) {
          escape = escapeValue.toString().charAt(0);
        } else {
          throw CannotTranslate.INSTANCE;
        }
      } else {
        escape = null;
      }
      final String fieldName = fieldName(operands.get(0));
      if (fieldName == null) {
        throw CannotTranslate.INSTANCE;
      }
      final String regex;
      try {
        regex = likeToRegex((String) value, escape);
      } catch (IllegalArgumentException e) {
        throw CannotTranslate.INSTANCE;
      }
      final Map<String, Object> regexOp = builder.map();
      regexOp.put("$regex", regex);
      if (!operator.isCaseSensitive()) {
        regexOp.put("$options", "i");
      }
      final Object predicate;
      if (negated || operator.isNegated()) {
        final Map<String, Object> notOp = builder.map();
        notOp.put("$not", regexOp);
        // SQL NOT LIKE yields UNKNOWN (and therefore filters the row out)
        // when the value is NULL or the field is missing, whereas MongoDB's
        // "$not: {$regex: ...}" matches such documents. Require the field to
        // be non-null to preserve SQL NULL semantics.
        notOp.put("$ne", null);
        predicate = notOp;
      } else {
        predicate = regexOp;
      }
      final Map<String, Object> fieldMap = builder.map();
      fieldMap.put(fieldName, predicate);
      regexMapList.add(fieldMap);
      return null;
    }

    /** Returns the MongoDB field name referenced by the left-hand side of a
     * LIKE expression, unwrapping casts; returns null if it is not a simple
     * field or map-item reference. */
    private @Nullable String fieldName(RexNode node) {
      switch (node.getKind()) {
      case INPUT_REF:
        final int index = ((RexInputRef) node).getIndex();
        return index >= 0 && index < fieldNames.size()
            ? fieldNames.get(index) : null;
      case CAST:
        return fieldName(((RexCall) node).operands.get(0));
      case ITEM:
        return MongoRules.isItem((RexCall) node);
      default:
        return null;
      }
    }

    /** Converts a SQL LIKE pattern to an equivalent (anchored) MongoDB
     * regular expression.
     *
     * <p>{@code %} becomes {@code [\s\S]*} so that it matches any number of
     * characters including line separators, and {@code _} becomes
     * {@code .}. All other regex meta-characters are escaped. The pattern is
     * anchored with {@code ^} and {@code \z} because SQL LIKE matches the
     * whole value, whereas MongoDB regular expressions match a substring. */
    static String likeToRegex(String pattern, @Nullable Character escapeChar) {
      final char escape = escapeChar == null ? 0 : escapeChar;
      final StringBuilder regex = new StringBuilder("^");
      final int length = pattern.length();
      for (int i = 0; i < length; i++) {
        final char c = pattern.charAt(i);
        if (c == escape) {
          if (i == length - 1) {
            throw new IllegalArgumentException(
                "LIKE pattern ends with the escape character: " + pattern);
          }
          final char next = pattern.charAt(++i);
          if (next != '%' && next != '_' && next != escape) {
            throw new IllegalArgumentException(
                "Invalid LIKE escape sequence in pattern: " + pattern);
          }
          appendLiteral(regex, next);
        } else if (c == '%') {
          regex.append("[\\s\\S]*");
        } else if (c == '_') {
          regex.append('.');
        } else {
          appendLiteral(regex, c);
        }
      }
      return regex.append("\\z").toString();
    }

    private static void appendLiteral(StringBuilder regex, char c) {
      if (REGEX_META_CHARACTERS.indexOf(c) >= 0) {
        regex.append('\\');
      }
      regex.append(c);
    }

    /** Translates a call to a binary operator, reversing arguments if
     * necessary. */
    private Void translateBinary(String op, String rop, RexCall call,
        Multimap<String, Pair<String, RexLiteral>> multimap, Map<String, RexLiteral> eqMap) {
      final RexNode left = call.operands.get(0);
      final RexNode right = call.operands.get(1);
      boolean b = translateBinary2(op, left, right, multimap, eqMap);
      if (b) {
        return null;
      }
      b = translateBinary2(rop, right, left, multimap, eqMap);
      if (b) {
        return null;
      }
      throw CannotTranslate.INSTANCE;
    }

    /** Translates a call to a binary operator. Returns whether successful. */
    private boolean translateBinary2(String op, RexNode left, RexNode right,
        Multimap<String, Pair<String, RexLiteral>> multimap, Map<String, RexLiteral> eqMap) {
      switch (right.getKind()) {
      case LITERAL:
        break;
      default:
        return false;
      }
      final RexLiteral rightLiteral = (RexLiteral) right;
      switch (left.getKind()) {
      case INPUT_REF:
        final RexInputRef left1 = (RexInputRef) left;
        String name = fieldNames.get(left1.getIndex());
        translateOp2(op, name, rightLiteral, multimap, eqMap);
        return true;
      case CAST:
        return translateBinary2(op, ((RexCall) left).operands.get(0), right, multimap, eqMap);
      case ITEM:
        String itemName = MongoRules.isItem((RexCall) left);
        if (itemName != null) {
          translateOp2(op, itemName, rightLiteral, multimap, eqMap);
          return true;
        }
        // fall through
      default:
        return false;
      }
    }

    private static void translateOp2(String op, String name, RexLiteral right,
        Multimap<String, Pair<String, RexLiteral>> multimap, Map<String, RexLiteral> eqMap) {
      if (op == null) {
        // E.g.: {deptno: 100}
        eqMap.put(name, right);
      } else {
        // E.g. {deptno: {$lt: 100}}
        // which may later be combined with other conditions:
        // E.g. {deptno: [$lt: 100, $gt: 50]}
        multimap.put(name, Pair.of(op, right));
      }
    }

    /** Translates is null/is not null to {$eq: null}/{$ne: null}. */
    private Void translateUnary(String op, RexCall call,
        Multimap<String, Pair<String, RexLiteral>> multimap, Map<String, RexLiteral> eqMap) {
      final RexNode left = call.operands.get(0);
      RelDataType nullType = rexBuilder.getTypeFactory().createSqlType(SqlTypeName.NULL);
      final RexNode right = rexBuilder.makeNullLiteral(nullType);
      if (!translateBinary2(op, left, right, multimap, eqMap)) {
        throw CannotTranslate.INSTANCE;
      }
      return null;
    }
  }
}
