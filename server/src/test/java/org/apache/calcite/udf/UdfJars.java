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

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URL;
import java.nio.file.Files;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Builds a temporary JAR that contains a test UDF class (and its nested
 * classes), copied out of the current test class path. */
public abstract class UdfJars {
  private UdfJars() {
  }

  public static File createJar(Class<?>... classes) {
    try {
      final File jar = File.createTempFile("calcite-udf-", ".jar");
      jar.deleteOnExit();
      try (ZipOutputStream zos =
          new ZipOutputStream(new FileOutputStream(jar))) {
        for (Class<?> clazz : classes) {
          writeClassEntries(zos, clazz);
        }
      }
      return jar;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void writeClassEntries(ZipOutputStream zos, Class<?> clazz)
      throws IOException {
    final ClassLoader loader = clazz.getClassLoader();
    final String base = clazz.getName().replace('.', '/');
    writeEntry(zos, loader, base + ".class");
    // Nested classes appear as "Outer$Inner.class" in the same package
    // directory on the class path; probe simple numeric and named forms via
    // getResource.
    final URL dir = loader.getResource(base.substring(0, base.lastIndexOf('/')));
    if (dir != null && "file".equals(dir.getProtocol())) {
      final File packageDir = new File(dir.getFile());
      final String simpleName = clazz.getSimpleName();
      final File[] files = packageDir.listFiles((d, name) ->
          name.startsWith(simpleName + "$") && name.endsWith(".class"));
      if (files != null) {
        final String packagePath =
            base.substring(0, base.lastIndexOf('/') + 1);
        for (File file : files) {
          final ZipEntry entry = new ZipEntry(packagePath + file.getName());
          zos.putNextEntry(entry);
          Files.copy(file.toPath(), zos);
          zos.closeEntry();
        }
      }
    }
  }

  private static void writeEntry(ZipOutputStream zos, ClassLoader loader,
      String resourcePath) throws IOException {
    final URL url = loader.getResource(resourcePath);
    if (url == null) {
      throw new IOException("class resource not found: " + resourcePath);
    }
    final ZipEntry entry = new ZipEntry(resourcePath);
    zos.putNextEntry(entry);
    try (java.io.InputStream in = url.openStream()) {
      byte[] buf = new byte[4096];
      int n;
      while ((n = in.read(buf)) > 0) {
        zos.write(buf, 0, n);
      }
    }
    zos.closeEntry();
  }
}
