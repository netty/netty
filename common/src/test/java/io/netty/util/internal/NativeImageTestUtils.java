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

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public final class NativeImageTestUtils {

    private NativeImageTestUtils() {
    }

    public static void assertInitializedAtRuntime(Class<?> clazz) throws IOException {
        Properties properties = new Properties();
        try (InputStream input = NativeImageTestUtils.class.getClassLoader().getResourceAsStream(
                "META-INF/native-image/io.netty/netty-common/native-image.properties")) {
            assertNotNull(input);
            properties.load(input);
        }

        String args = properties.getProperty("Args");
        assertNotNull(args);
        String initializeAtRunTime = "--initialize-at-run-time=";
        assertTrue(Arrays.stream(args.split("\\s+"))
                .filter(argument -> argument.startsWith(initializeAtRunTime))
                .anyMatch(argument -> Arrays.asList(argument.substring(initializeAtRunTime.length())
                        .split(",")).contains(clazz.getName())));
    }
}
