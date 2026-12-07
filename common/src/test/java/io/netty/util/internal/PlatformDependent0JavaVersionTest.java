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

import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.parallel.Resources.SYSTEM_PROPERTIES;

@ResourceLock(SYSTEM_PROPERTIES)
class PlatformDependent0JavaVersionTest {
    @ParameterizedTest
    @CsvSource({ "1.8, 8", "24, 24", "not-a-version, 6", ", 6" })
    void capturesNativeImageVersionDuringInitialization(String buildVersion, int expectedVersion) throws Exception {
        String imageCode = "org.graalvm.nativeimage.imagecode";
        String specVersion = "java.specification.version";
        String previousImageCode = System.getProperty(imageCode);
        String previousSpecVersion = System.getProperty(specVersion);
        URL classes = PlatformDependent0.class.getProtectionDomain().getCodeSource().getLocation();
        try (URLClassLoader loader = new URLClassLoader(new URL[] { classes }, null)) {
            System.setProperty(imageCode, "buildtime");
            restoreProperty(specVersion, buildVersion);
            Class<?> holder = Class.forName(PlatformDependent0.class.getName() + "$JavaVersion", true, loader);
            System.setProperty(specVersion, "25");
            Field version = holder.getDeclaredField("JAVA_VERSION");
            version.setAccessible(true);
            assertThat(version.getInt(null)).isEqualTo(expectedVersion);
        } finally {
            restoreProperty(imageCode, previousImageCode);
            restoreProperty(specVersion, previousSpecVersion);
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
