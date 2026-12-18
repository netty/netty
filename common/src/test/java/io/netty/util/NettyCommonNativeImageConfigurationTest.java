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
package io.netty.util;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NettyCommonNativeImageConfigurationTest {

    @ParameterizedTest
    @ValueSource(strings = { "io.netty.util.internal.PlatformDependent", "io.netty.util.internal.PlatformDependent0" })
    void platformDependentClassesAreInitializedAtRuntime(String className) throws IOException {
        assertInitializedAtRuntime(className);
    }

    private static void assertInitializedAtRuntime(String className) throws IOException {
        Properties properties = new Properties();
        InputStream input = NettyCommonNativeImageConfigurationTest.class.getClassLoader().getResourceAsStream(
                "META-INF/native-image/io.netty/netty-common/native-image.properties");
        assertNotNull(input);
        try {
            properties.load(input);
        } finally {
            input.close();
        }

        String args = properties.getProperty("Args");
        assertNotNull(args);
        boolean found = false;
        String prefix = "--initialize-at-run-time=";
        for (String argument : args.split("\\s+")) {
            if (argument.startsWith(prefix) &&
                    Arrays.asList(argument.substring(prefix.length()).split(",")).contains(className)) {
                found = true;
                break;
            }
        }
        assertTrue(found, className);
    }
}
