/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 *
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
package org.apache.calcite.sql2rel;

import org.apache.calcite.config.CalciteConnectionProperty;
import org.apache.calcite.config.Lex;
import org.apache.calcite.plan.RelOptLattice;
import org.apache.calcite.plan.RelOptMaterialization;
import org.apache.calcite.plan.RelOptPlanner;
import org.apache.calcite.plan.RelOptUtil;
import org.apache.calcite.plan.RelTraitSet;
import org.apache.calcite.rel.RelNode;
import org.apache.calcite.rel.RelVisitor;
import org.apache.calcite.rel.core.Correlate;
import org.apache.calcite.rel.core.RelFactories;
import org.apache.calcite.rel.core.Window;
import org.apache.calcite.rel.metadata.DefaultRelMetadataProvider;
import org.apache.calcite.rel.rules.CoreRules;
import org.apache.calcite.runtime.Hook;
import org.apache.calcite.sql.SqlExplainLevel;
import org.apache.calcite.test.CalciteAssert;
import org.apache.calcite.tools.Program;
import org.apache.calcite.tools.Programs;
import org.apache.calcite.tools.RelBuilder;
import org.apache.calcite.util.Holder;
import org.apache.calcite.util.Util;

import com.google.common.collect.ImmutableList;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.function.Consumer;

import static org.hamcrest.CoreMatchers.allOf;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;

/**
 * Tests that {@link TopDownGeneralDecorrelator} removes the correlation from
 * queries whose plan contains a {@link Window} relational node, and that the
 * query results are consistent with the old {@link RelDecorrelator} path.
 *
 * <p>Each test runs the same query twice:
 *
 * <ol>
 *   <li>through the regular planning path, which decorrelates with
 *   {@link RelDecorrelator};</li>
 *   <li>through a custom program that materializes window functions into
 *   {@link Window} relational nodes <em>before</em> decorrelation and then
 *   decorrelates with {@link TopDownGeneralDecorrelator}. For this run the
 *   tests also assert the relational plans before and after decorrelation,
 *   proving that the new framework really executed (the plan before
 *   decorrelation really contains a correlated {@link Window} node) and that
 *   no {@link Correlate} node, correlated variable or unresolved correlated
 *   reference remains afterwards.</li>
 * </ol>
 */
class TopDownGeneralDecorrelatorTest {

  /** Runs a query through the regular planning path, which decorrelates with
   * {@link RelDecorrelator}. */
  private static CalciteAssert.AssertQuery withOldDecorrelator(String sql) {
    return CalciteAssert.that()
        .with(CalciteConnectionProperty.LEX, Lex.JAVA)
        .with(CalciteConnectionProperty.FORCE_DECORRELATE, true)
        .query(sql);
  }

  /** Runs a query with a program that materializes window functions into
   * {@link Window} relational nodes before decorrelation and then decorrelates
   * with {@link TopDownGeneralDecorrelator}. The plans right before and after
   * decorrelation are captured into {@code beforeDecorrelate} and
   * {@code afterDecorrelate}. */
  private static CalciteAssert.AssertQuery withNewDecorrelator(String sql,
      Holder<RelNode> beforeDecorrelate, Holder<RelNode> afterDecorrelate) {
    final Program subQueryAndWindow =
        Programs.hep(
            ImmutableList.of(
                CoreRules.FILTER_SUB_QUERY_TO_MARK_CORRELATE,
                CoreRules.PROJECT_SUB_QUERY_TO_MARK_CORRELATE,
                CoreRules.PROJECT_TO_LOGICAL_PROJECT_AND_WINDOW),
            true,
            DefaultRelMetadataProvider.INSTANCE);
    final Program topDownGeneralDecorrelate = new Program() {
      @Override public RelNode run(RelOptPlanner planner, RelNode rel,
          RelTraitSet requiredOutputTraits, List<RelOptMaterialization> materializations,
          List<RelOptLattice> lattices) {
        beforeDecorrelate.set(rel);
        final RelBuilder relBuilder =
            RelFactories.LOGICAL_BUILDER.create(rel.getCluster(), null);
        final RelNode decorrelated =
            TopDownGeneralDecorrelator.decorrelateQuery(rel, relBuilder);
        afterDecorrelate.set(decorrelated);
        return decorrelated;
      }
    };
    // Uses the planner's own (default) rule set for the implementation pass,
    // mirroring the main volcano pass of Programs.standard().
    final Program implement = (planner, rel, requiredOutputTraits, materializations,
        lattices) -> {
      planner.setRoot(rel);
      final RelNode rootRel2 = planner.changeTraits(rel, requiredOutputTraits);
      planner.setRoot(rootRel2);
      return planner.findBestExp();
    };
    final Program calc = Programs.calc(DefaultRelMetadataProvider.INSTANCE);
    return CalciteAssert.that()
        .with(CalciteConnectionProperty.LEX, Lex.JAVA)
        .with(CalciteConnectionProperty.FORCE_DECORRELATE, false)
        .withHook(Hook.PROGRAM, (Consumer<Holder<Program>>) program ->
            program.set(
                Programs.sequence(
                    subQueryAndWindow, topDownGeneralDecorrelate, implement, calc)))
        .query(sql);
  }

  /** Returns whether the relational tree contains a node of the given type. */
  private static boolean containsRel(RelNode rel, Class<? extends RelNode> clazz) {
    try {
      new RelVisitor() {
        @Override public void visit(RelNode node, int ordinal, RelNode parent) {
          if (clazz.isInstance(node)) {
            throw Util.FoundOne.NULL;
          }
          super.visit(node, ordinal, parent);
        }
      }.go(rel);
      return false;
    } catch (Util.FoundOne e) {
      return true;
    }
  }

  /** Asserts that the new framework really executed: the plan before
   * decorrelation contains a correlated {@link Window} node, and after
   * decorrelation no {@link Correlate} node, correlated variable or unresolved
   * correlated reference remains, while the window is preserved. */
  private static void assertWindowDecorrelated(RelNode before, RelNode after) {
    assertThat("plan before decorrelation must contain a Correlate",
        containsRel(before, Correlate.class), is(true));
    assertThat("plan before decorrelation must contain a Window",
        containsRel(before, Window.class), is(true));

    assertThat("plan after decorrelation must not contain a Correlate",
        containsRel(after, Correlate.class), is(false));
    assertThat("plan after decorrelation must still contain the Window",
        containsRel(after, Window.class), is(true));

    // no correlated variable or field access on a correlated variable may remain
    final RelOptUtil.VariableUsedVisitor variableUsedVisitor =
        new RelOptUtil.VariableUsedVisitor(null);
    new RelVisitor() {
      @Override public void visit(RelNode node, int ordinal, RelNode parent) {
        node.accept(variableUsedVisitor);
        if (node instanceof Window) {
          // Window does not implement accept(RexShuttle)
          Window window = (Window) node;
          for (Window.Group group : window.groups) {
            group.lowerBound.accept(variableUsedVisitor);
            group.upperBound.accept(variableUsedVisitor);
            group.aggCalls.forEach(aggCall -> aggCall.accept(variableUsedVisitor));
          }
        }
        super.visit(node, ordinal, parent);
      }
    }.go(after);
    assertThat("no correlated variable may remain", variableUsedVisitor.variables.isEmpty(),
        is(true));
    assertThat("no unresolved correlated reference may remain",
        RelOptUtil.toString(after), not(containsString("$cor")));
  }

  /** The correlation is in a filter below the window; the window has its own
   * PARTITION BY and ORDER BY. */
  @Test void testWindowWithCorrelationBelow() {
    final String sql = "with t1(deptno, sal) as (values (10, 100), (20, 200), (30, 300)),\n"
        + "t2(deptno, sal) as (values (10, 50), (10, 150), (20, 250), (30, 350))\n"
        + "select deptno, sal from t1\n"
        + "where sal < some (\n"
        + "  select rn * 100 from (\n"
        + "    select row_number() over (partition by deptno order by sal) rn\n"
        + "    from t2 where t2.deptno = t1.deptno))";
    final String[] expected = {"deptno=10; sal=100"};

    withOldDecorrelator(sql).returnsUnordered(expected);

    final Holder<RelNode> before = Holder.empty();
    final Holder<RelNode> after = Holder.empty();
    withNewDecorrelator(sql, before, after)
        .explainHookMatches(SqlExplainLevel.NO_ATTRIBUTES,
            allOf(containsString("EnumerableWindow"),
                not(containsString("Correlate")),
                not(containsString("$cor"))))
        .returnsUnordered(expected);
    assertWindowDecorrelated(before.get(), after.get());
  }

  /** The correlation and the window partition key contain NULL values. */
  @Test void testWindowWithNullCorrelation() {
    final String sql = "with t1(deptno, sal) as (values (10, 100), (null, 200), (30, 300)),\n"
        + "t2(deptno, sal) as (values (10, 50), (null, 60), (null, 70), (30, 350))\n"
        + "select deptno, sal from t1\n"
        + "where sal < some (\n"
        + "  select cnt * 150 from (\n"
        + "    select count(*) over (partition by deptno) cnt\n"
        + "    from t2 where t2.deptno is not distinct from t1.deptno))";
    final String[] expected = {"deptno=10; sal=100", "deptno=null; sal=200"};

    withOldDecorrelator(sql).returnsUnordered(expected);

    final Holder<RelNode> before = Holder.empty();
    final Holder<RelNode> after = Holder.empty();
    withNewDecorrelator(sql, before, after)
        .explainHookMatches(SqlExplainLevel.NO_ATTRIBUTES,
            allOf(containsString("EnumerableWindow"),
                not(containsString("Correlate")),
                not(containsString("$cor"))))
        .returnsUnordered(expected);
    assertWindowDecorrelated(before.get(), after.get());
  }

  /** The correlated subquery matches no row, so the window input is empty for
   * every outer-row binding. */
  @Test void testWindowWithEmptyInput() {
    final String sql = "with t1(deptno, sal) as (values (10, 100), (20, 200)),\n"
        + "t2(deptno, sal) as (values (99, 50))\n"
        + "select deptno, sal from t1\n"
        + "where sal < some (\n"
        + "  select rn * 100 from (\n"
        + "    select row_number() over (partition by deptno order by sal) rn\n"
        + "    from t2 where t2.deptno = t1.deptno))";
    final String[] expected = {};

    withOldDecorrelator(sql).returnsUnordered(expected);

    final Holder<RelNode> before = Holder.empty();
    final Holder<RelNode> after = Holder.empty();
    withNewDecorrelator(sql, before, after)
        .explainHookMatches(SqlExplainLevel.NO_ATTRIBUTES,
            allOf(containsString("EnumerableWindow"),
                not(containsString("Correlate")),
                not(containsString("$cor"))))
        .returnsUnordered(expected);
    assertWindowDecorrelated(before.get(), after.get());
  }

  /** The window input relation is empty. */
  @Test void testWindowWithEmptyInputRelation() {
    final String sql = "with t1(deptno, sal) as (values (10, 100), (20, 200)),\n"
        + "t2(deptno, sal) as (select deptno, sal from (values (99, 50)) as t(deptno, sal)"
        + " where false)\n"
        + "select deptno, sal from t1\n"
        + "where sal < some (\n"
        + "  select rn * 100 from (\n"
        + "    select row_number() over (partition by deptno order by sal) rn\n"
        + "    from t2 where t2.deptno = t1.deptno))";
    final String[] expected = {};

    withOldDecorrelator(sql).returnsUnordered(expected);

    final Holder<RelNode> before = Holder.empty();
    final Holder<RelNode> after = Holder.empty();
    // the window may be pruned away entirely because the input is empty,
    // so only check that no correlation remains in the final plan
    withNewDecorrelator(sql, before, after)
        .explainHookMatches(SqlExplainLevel.NO_ATTRIBUTES,
            allOf(not(containsString("Correlate")),
                not(containsString("$cor"))))
        .returnsUnordered(expected);
    assertWindowDecorrelated(before.get(), after.get());
  }

  /** The correlation is inside the window aggregate call operand. */
  @Test void testWindowWithCorrelatedOperand() {
    final String sql = "with t1(deptno, bonus) as (values (10, 1000), (20, 2000)),\n"
        + "t2(deptno, sal) as (values (10, 50), (10, 150), (20, 250))\n"
        + "select deptno from t1\n"
        + "where 1000 < some (\n"
        + "  select sum(sal + t1.bonus) over (partition by t2.deptno) from t2)";
    final String[] expected = {"deptno=10", "deptno=20"};

    withOldDecorrelator(sql).returnsUnordered(expected);

    final Holder<RelNode> before = Holder.empty();
    final Holder<RelNode> after = Holder.empty();
    withNewDecorrelator(sql, before, after)
        .explainHookMatches(SqlExplainLevel.NO_ATTRIBUTES,
            allOf(containsString("EnumerableWindow"),
                not(containsString("Correlate")),
                not(containsString("$cor"))))
        .returnsUnordered(expected);
    assertWindowDecorrelated(before.get(), after.get());
  }

  /** The domain D is pushed down through an Aggregate below the Window, so the
   * fields of the window input are reordered. */
  @Test void testWindowWithFieldReorder() {
    final String sql = "with t1(deptno, sal) as (values (10, 100), (20, 200)),\n"
        + "t2(deptno, sal) as (values (10, 50), (10, 150), (20, 250), (20, 350))\n"
        + "select deptno, sal from t1\n"
        + "where sal < some (\n"
        + "  select rn * 100 from (\n"
        + "    select row_number() over (order by c) rn\n"
        + "    from (select deptno, count(*) c from t2 where t2.sal > t1.sal"
        + " group by deptno) t))";
    final String[] expected = {"deptno=10; sal=100"};

    withOldDecorrelator(sql).returnsUnordered(expected);

    final Holder<RelNode> before = Holder.empty();
    final Holder<RelNode> after = Holder.empty();
    withNewDecorrelator(sql, before, after)
        .explainHookMatches(SqlExplainLevel.NO_ATTRIBUTES,
            allOf(containsString("EnumerableWindow"),
                not(containsString("Correlate")),
                not(containsString("$cor"))))
        .returnsUnordered(expected);
    assertWindowDecorrelated(before.get(), after.get());
  }
}
