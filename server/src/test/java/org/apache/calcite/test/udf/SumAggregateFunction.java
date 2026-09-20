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

/**
 * Aggregate function with static {@code init}, {@code add} and
 * {@code result} methods; used to test {@code CREATE FUNCTION}.
 */
public class SumAggregateFunction {
  private SumAggregateFunction() {
  }

  /** Returns the initial accumulator. */
  public static long init() {
    return 0L;
  }

  /** Adds a value to the accumulator. */
  public static long add(long accumulator, int value) {
    return accumulator + value;
  }

  /** Returns the final result. */
  public static long result(long accumulator) {
    return accumulator;
  }
}
