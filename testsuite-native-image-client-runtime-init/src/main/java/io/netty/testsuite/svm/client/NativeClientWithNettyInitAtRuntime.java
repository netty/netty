/*
 * Copyright 2020 The Netty Project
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
package io.netty.testsuite.svm.client;

import io.netty.util.NetUtil;
import io.netty.util.internal.PlatformDependent;

/**
 * A client that checks NetUtil and direct-memory limits at native image runtime.
 */
public final class NativeClientWithNettyInitAtRuntime {
    /**
     * Main entry point (not instantiable)
     */
    private NativeClientWithNettyInitAtRuntime() {
    }

    public static void main(String[] args) {
        System.out.println(NetUtil.LOCALHOST4);
        System.out.println(NetUtil.LOCALHOST6);
        System.out.println(NetUtil.LOCALHOST);

        // Expected limits, when supplied, are in MiB.
        long expectedEstimate = args.length == 0 ? Runtime.getRuntime().maxMemory() : toBytes(args[0]);
        long expectedLimit = args.length < 2 ? expectedEstimate : toBytes(args[1]);
        long estimate = PlatformDependent.estimateMaxDirectMemory();
        if (estimate != expectedEstimate) {
            throw new AssertionError("Expected direct memory estimate " + expectedEstimate + ", got " + estimate);
        }
        long limit = PlatformDependent.maxDirectMemory();
        if (limit != expectedLimit) {
            throw new AssertionError("Expected Netty direct memory limit " + expectedLimit + ", got " + limit);
        }
    }

    private static long toBytes(String mebibytes) {
        return Long.parseLong(mebibytes) * 1024 * 1024;
    }
}
