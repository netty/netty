/*
 * Copyright 2017 The Netty Project
 *
 * The Netty Project licenses this file to you under the Apache License,
 * version 2.0 (the "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations
 * under the License.
 */
package io.netty.handler.codec.http;

import org.junit.jupiter.api.Test;

import java.net.URL;
import java.net.URLClassLoader;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;

/**
 * A test to validate that any order of initialization of {@link EmptyHttpHeaders}, {@link HttpHeaders} and
 * {@link HttpUtil} results in {@link EmptyHttpHeaders#INSTANCE} and {@link HttpHeaders#EMPTY_HEADERS} being non-null.
 *
 * Since this is testing static initialization, and {@link HttpHeadersInitializer} has already initialized the header
 * classes, each test method loads its own copy of the classes in a new class loader.
 */
public class EmptyHttpHeadersInitializationTest {

    @Test
    public void testEmptyHttpHeadersFirst() throws Exception {
        try (CodecHttpClassLoader loader = new CodecHttpClassLoader()) {
            assertNotNull(loader.staticField(EmptyHttpHeaders.class, "INSTANCE"));
            assertNotNull(loader.staticField(HttpHeaders.class, "EMPTY_HEADERS"));
        }
    }

    @Test
    public void testHttpHeadersFirst() throws Exception {
        try (CodecHttpClassLoader loader = new CodecHttpClassLoader()) {
            assertNotNull(loader.staticField(HttpHeaders.class, "EMPTY_HEADERS"));
            assertNotNull(loader.staticField(EmptyHttpHeaders.class, "INSTANCE"));
        }
    }

    @Test
    public void testHttpUtilFirst() throws Exception {
        try (CodecHttpClassLoader loader = new CodecHttpClassLoader()) {
            Class.forName(HttpUtil.class.getName(), true, loader);
            assertNotNull(loader.staticField(EmptyHttpHeaders.class, "INSTANCE"));
            assertNotNull(loader.staticField(HttpHeaders.class, "EMPTY_HEADERS"));
        }
    }

    /**
     * Defines the classes of this package itself instead of delegating to its parent.
     */
    private static final class CodecHttpClassLoader extends URLClassLoader {
        private static final String PACKAGE_PREFIX = HttpHeaders.class.getPackage().getName() + '.';

        CodecHttpClassLoader() {
            super(new URL[] { HttpHeaders.class.getProtectionDomain().getCodeSource().getLocation() },
                    HttpHeaders.class.getClassLoader());
        }

        Object staticField(Class<?> type, String name) throws Exception {
            Class<?> copy = loadClass(type.getName());
            assertNotSame(type, copy);
            return copy.getField(name).get(null);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith(PACKAGE_PREFIX)) {
                return super.loadClass(name, resolve);
            }
            synchronized (getClassLoadingLock(name)) {
                Class<?> type = findLoadedClass(name);
                if (type == null) {
                    type = findClass(name);
                }
                if (resolve) {
                    resolveClass(type);
                }
                return type;
            }
        }
    }
}
