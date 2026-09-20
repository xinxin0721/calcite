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
package org.apache.calcite.test.udf;

import org.apache.calcite.DataContext;
import org.apache.calcite.linq4j.AbstractEnumerable;
import org.apache.calcite.linq4j.Enumerable;
import org.apache.calcite.linq4j.Enumerator;
import org.apache.calcite.rel.type.RelDataType;
import org.apache.calcite.rel.type.RelDataTypeFactory;
import org.apache.calcite.schema.ScannableTable;
import org.apache.calcite.schema.impl.AbstractTable;
import org.apache.calcite.sql.type.SqlTypeName;

import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Table function whose {@code eval} method returns a {@link ScannableTable};
 * used to test {@code CREATE FUNCTION}.
 */
public class FibonacciTableFunction {
  private FibonacciTableFunction() {
  }

  /** Returns a table of the Fibonacci numbers that are less than
   * {@code limit}. */
  public static ScannableTable eval(long limit) {
    return new FibonacciTable(limit);
  }

  /** Table of Fibonacci numbers less than a limit. */
  private static class FibonacciTable extends AbstractTable
      implements ScannableTable {
    private final long limit;

    FibonacciTable(long limit) {
      this.limit = limit;
    }

    @Override public RelDataType getRowType(RelDataTypeFactory typeFactory) {
      return typeFactory.builder().add("N", SqlTypeName.BIGINT).build();
    }

    @Override public Enumerable<@Nullable Object[]> scan(DataContext root) {
      return new AbstractEnumerable<@Nullable Object[]>() {
        @Override public Enumerator<@Nullable Object[]> enumerator() {
          return new Enumerator<@Nullable Object[]>() {
            private long current;
            private long next = 1;

            @Override public Object[] current() {
              return new Object[] {current};
            }

            @Override public boolean moveNext() {
              long following = current + next;
              current = next;
              next = following;
              return current < limit;
            }

            @Override public void reset() {
              throw new UnsupportedOperationException();
            }

            @Override public void close() {
            }
          };
        }
      };
    }
  }
}
