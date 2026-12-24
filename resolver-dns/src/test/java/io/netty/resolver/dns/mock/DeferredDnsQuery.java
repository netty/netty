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
package io.netty.resolver.dns.mock;

import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.ImmediateEventExecutor;
import io.netty.util.concurrent.Promise;
import io.netty.util.internal.UnstableApi;

/**
 * The queries deferred by a {@link DeferredDnsAnswer}, available once one has been received: releasing it sends their
 * answers, and the answers to the next ones at once. It is released once, with the records, computed then, or with a
 * response code:
 * <pre>{@code
 * DeferredDnsQuery query = deferred.queried().sync().getNow();
 * query.release();                          // the records
 * query.release(DnsResponseCode.SERVFAIL);  // or a response code
 * }</pre>
 */
@UnstableApi
public final class DeferredDnsQuery {

    private final Promise<DnsResponseCode> released = ImmediateEventExecutor.INSTANCE.newPromise();

    DeferredDnsQuery() {
    }

    /**
     * Sends the answers with the records.
     *
     * @throws IllegalStateException if already released
     */
    public void release() {
        released.setSuccess(null);
    }

    /**
     * Sends the answers with {@code code} and no records.
     *
     * @throws IllegalStateException if already released
     */
    public void release(DnsResponseCode code) {
        released.setSuccess(code);
    }

    /**
     * Returns a future completed once released, with the response code, or {@code null} to answer with the records.
     */
    Future<DnsResponseCode> released() {
        return released;
    }
}
