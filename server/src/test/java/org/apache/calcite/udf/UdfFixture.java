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
package org.apache.calcite.udf;

import org.apache.calcite.DataContext;
import org.apache.calcite.linq4j.AbstractEnumerable;
import org.apache.calcite.linq4j.Enumerable;
import org.apache.calcite.linq4j.Enumerator;
import org.apache.calcite.linq4j.Linq4j;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.schema.ScannableTable;
import org.apache.calcite.schema.Statistic;
import org.apache.calcite.schema.Statistics;
import org.apache.calcite.schema.TranslatableTable;
import org.apache.calcite.schema.impl.AbstractTable;

import org.checkerframework.checker.nullness.qual.Nullable;

import java.util.Arrays;
import java.util.List;

/** Test fixtures used by {@code CREATE FUNCTION} tests.
 *
 * <p>The classes are public top-level classes so that they are loadable by
 * name from a class loader (including one created for a USING JAR clause). */
public abstract class UdfFixture {
  private UdfFixture() {
  }

  /** Scalar function with a static {@code eval} method and one parameter. */
  public static class AddOne {
    public static int eval(int v) {
      return v + 1;
    }
  }

  /** Second scalar-function implementation used to test OR REPLACE. */
  public static class AddTwo {
    public static int eval(int v) {
      return v + 2;
    }
  }

  /** Scalar function with an instance {@code eval} method; requires a public
   * default constructor. */
  public static class MultiplyThree {
    public MultiplyThree() {
    }

    public int eval(int v) {
      return v * 3;
    }
  }

  /** Aggregate function (UDAF) implemented with static methods. */
  public static class MyStaticSum {
    public static long init() {
      return 0L;
    }

    public static long add(long accumulator, int v) {
      return accumulator + v;
    }

    public static long result(long accumulator) {
      return accumulator;
    }
  }

  /** Table function: {@code eval} returns a {@link ScannableTable} and takes a
   * parameter. */
  public static class StringTableFunction {
    public static ScannableTable eval(String s) {
      final Object[][] rows = {
          {s},
          {s + s}
      };
      return new ListTable(Arrays.asList(rows));
    }
  }

  /** Table macro: {@code eval} takes a parameter and returns a
   * {@link TranslatableTable}. */
  public static class ValuesTableMacro {
    public static TranslatableTable eval(int v) {
      return new ValuesTable(v);
    }
  }

  /** Class without an {@code eval}, {@code init}/{@code add} contract. */
  public static class NotAFunction {
    public int compute(int v) {
      return v;
    }
  }

  /** Class whose instance {@code eval} requires a constructor that is not
   * available. */
  public static class NoDefaultConstructor {
    public NoDefaultConstructor(int x) {
      // no public default constructor
      org.apache.calcite.util.Util.discard(x);
    }

    public int eval(int v) {
      return v;
    }
  }

  /** Aggregate contract present but the first parameter of {@code add} is not
   * the accumulator type. */
  public static class BadAggregate {
    public static long init() {
      return 0L;
    }

    public static int add(int accumulator, int v) {
      // First parameter must be the long returned by init, not int.
      return accumulator + v;
    }
  }

  /** Class with two {@code eval} methods; the method to use is ambiguous. */
  public static class AmbiguousEval {
    public static int eval(int v) {
      return v;
    }

    public static int eval(int v, int x) {
      return v + x;
    }
  }

  /** Simple in-memory translatable table with a single INT column. */
  public static class ValuesTable
      extends org.apache.calcite.adapter.java.AbstractQueryableTable
      implements TranslatableTable {
    private final int value;

    public ValuesTable(int value) {
      super(Integer.class);
      this.value = value;
    }

    @Override public RelDataType getRowType(RelDataTypeFactory typeFactory) {
      return typeFactory.builder()
          .add("V", typeFactory.createJavaType(Integer.class))
          .build();
    }

    @Override public Statistic getStatistic() {
      return Statistics.UNKNOWN;
    }

    @Override public org.apache.calcite.rel.RelNode toRel(
        org.apache.calcite.plan.RelOptTable.ToRelContext context,
        org.apache.calcite.plan.RelOptTable relOptTable) {
      return org.apache.calcite.adapter.enumerable.EnumerableTableScan
          .create(context.getCluster(), relOptTable);
    }

    @Override public <T> org.apache.calcite.linq4j.Queryable<T> asQueryable(
        org.apache.calcite.linq4j.QueryProvider queryProvider,
        org.apache.calcite.schema.SchemaPlus schema, String tableName) {
      return new org.apache.calcite.schema.impl.AbstractTableQueryable<T>(
          queryProvider, schema, this, tableName) {
        @Override public org.apache.calcite.linq4j.Enumerator<T> enumerator() {
          final Object[] row = {value};
          return new org.apache.calcite.linq4j.Enumerator<T>() {
            private boolean beforeFirst = true;

            @Override public T current() {
              //noinspection unchecked
              return (T) (Integer) row[0];
            }

            @Override public boolean moveNext() {
              if (beforeFirst) {
                beforeFirst = false;
                return true;
              }
              return false;
            }

            @Override public void reset() {
              beforeFirst = true;
            }

            @Override public void close() {
            }
          };
        }
      };
    }

    @Override public org.apache.calcite.linq4j.tree.Expression
        getExpression(org.apache.calcite.schema.SchemaPlus schema,
            String tableName, Class clazz) {
      final org.apache.calcite.linq4j.tree.MethodCallExpression
          queryableExpression =
          org.apache.calcite.linq4j.tree.Expressions.call(
              org.apache.calcite.linq4j.tree.Expressions.new_(
                  ValuesTable.class,
                  org.apache.calcite.linq4j.tree.Expressions.constant(value)),
              org.apache.calcite.util.BuiltInMethod
                  .QUERYABLE_TABLE_AS_QUERYABLE.method,
              org.apache.calcite.linq4j.tree.Expressions.constant(null),
              org.apache.calcite.schema.Schemas.expression(schema),
              org.apache.calcite.linq4j.tree.Expressions.constant(tableName));
      return org.apache.calcite.linq4j.tree.Expressions.call(
          queryableExpression,
          org.apache.calcite.util.BuiltInMethod.QUERYABLE_AS_ENUMERABLE
              .method);
    }
  }

  /** Simple in-memory scannable table with a single VARCHAR column. */
  public static class ListTable extends AbstractTable
      implements ScannableTable {
    private final List<Object[]> rows;

    ListTable(List<Object[]> rows) {
      this.rows = rows;
    }

    @Override public RelDataType getRowType(RelDataTypeFactory typeFactory) {
      return typeFactory.builder()
          .add("S", typeFactory.createJavaType(String.class))
          .build();
    }

    @Override public Statistic getStatistic() {
      return Statistics.UNKNOWN;
    }

    @Override public Enumerable<@Nullable Object[]> scan(DataContext root) {
      return new AbstractEnumerable<Object[]>() {
        @Override public Enumerator<Object[]> enumerator() {
          return Linq4j.enumerator(rows);
        }
      };
    }
  }
}
