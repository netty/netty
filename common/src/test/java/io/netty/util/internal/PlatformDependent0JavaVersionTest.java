/*
 * Copyright 2026 The Netty Project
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
package io.netty.util.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.security.Permission;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES;

@ResourceLock(SYSTEM_PROPERTIES)
class PlatformDependent0JavaVersionTest {
    private static final String IMAGE_CODE = "org.graalvm.nativeimage.imagecode";

    @ParameterizedTest
    @CsvSource({ "1.8, 8", "24, 24", "not-a-version, 6", ", 6" })
    void capturesNativeImageVersionDuringInitialization(String buildVersion, int expectedVersion) throws Exception {
        assertNativeImageVersion(buildVersion, expectedVersion);
    }

    @Test
    void capturesNativeImageVersionWithoutLoggingUnderSecurityManager() throws Exception {
        SecurityManager previous = System.getSecurityManager();
        // Exercise the privileged path without denying either build-time property read.
        setSecurityManagerOrSkip(new SecurityManager() {
            @Override
            public void checkPermission(Permission permission) {
                // Allow all operations.
            }
        });
        try {
            assertNativeImageVersion("24", 24);
        } finally {
            System.setSecurityManager(previous);
        }
    }

    private static void assertNativeImageVersion(String buildVersion, int expectedVersion) throws Exception {
        String specVersion = "java.specification.version";
        String previousImageCode = System.getProperty(IMAGE_CODE);
        String previousSpecVersion = System.getProperty(specVersion);
        URL classes = PlatformDependent0.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader loader = new URLClassLoader(new URL[] { classes }, null) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("io.netty.util.internal.logging.")) {
                    throw new AssertionError("JavaVersion must not load logging classes at build time: " + name);
                }
                return super.loadClass(name, resolve);
            }
        }) {
            System.setProperty(IMAGE_CODE, "buildtime");
            restoreProperty(specVersion, buildVersion);
            Class<?> holder = Class.forName(PlatformDependent0.class.getName() + "$JavaVersion", true, loader);
            System.setProperty(specVersion, "25");
            Field version = holder.getDeclaredField("JAVA_VERSION");
            version.setAccessible(true);
            assertThat(version.getInt(null)).isEqualTo(expectedVersion);
        } finally {
            restoreProperty(IMAGE_CODE, previousImageCode);
            restoreProperty(specVersion, previousSpecVersion);
        }
    }

    @Test
    void detectsJavaVersionWhenNativeImagePropertyAccessIsDenied() throws Exception {
        int expectedVersion = PlatformDependent0.javaVersion();
        URL classes = PlatformDependent0.class.getProtectionDomain().getCodeSource().getLocation();
        SecurityManager previous = System.getSecurityManager();
        final Thread testThread = Thread.currentThread();

        // Initialize a fresh copy; other tests may already have initialized PlatformDependent0.
        try (URLClassLoader loader = new URLClassLoader(new URL[] { classes }, null)) {
            setSecurityManagerOrSkip(new SecurityManager() {
                @Override
                public void checkPropertyAccess(String key) {
                    if (Thread.currentThread() == testThread && IMAGE_CODE.equals(key)) {
                        throw new SecurityException(key);
                    }
                }

                @Override
                public void checkPermission(Permission permission) {
                    // Allow all other operations, including restoring the original security manager.
                }
            });

            Object version;
            try {
                Class<?> platform = Class.forName(PlatformDependent0.class.getName(), true, loader);
                Method javaVersion = platform.getDeclaredMethod("javaVersion");
                javaVersion.setAccessible(true);
                version = javaVersion.invoke(null);
            } finally {
                System.setSecurityManager(previous);
            }
            assertThat(version).isEqualTo(expectedVersion);
        }
    }

    private static void setSecurityManagerOrSkip(SecurityManager manager) {
        try {
            System.setSecurityManager(manager);
        } catch (UnsupportedOperationException e) {
            // The Security Manager is permanently disabled on JDK 24 and later (JEP 486).
            assumeTrue(false, "Setting a SecurityManager is not supported");
        }
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }
}
