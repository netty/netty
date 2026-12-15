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
package io.netty.handler.codec.http3;

import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.handler.codec.quic.QuicStreamChannel;
import io.netty.handler.codec.quic.QuicStreamType;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GenericFutureListener;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

public class QpackAttributesTest {

    @Test
    public void removedEncoderStreamListenerIsNotNotified() throws Exception {
        EmbeddedQuicChannel parent = new EmbeddedQuicChannel(true);
        EmbeddedQuicStreamChannel encoderStream = null;
        try {
            QpackAttributes attributes = new QpackAttributes(parent, false);
            AtomicInteger removed = new AtomicInteger();
            AtomicInteger kept = new AtomicInteger();
            GenericFutureListener<Future<? super QuicStreamChannel>> removedListener =
                    future -> removed.incrementAndGet();
            GenericFutureListener<Future<? super QuicStreamChannel>> keptListener =
                    future -> kept.incrementAndGet();
            attributes.whenEncoderStreamAvailable(removedListener);
            attributes.whenEncoderStreamAvailable(keptListener);

            attributes.removeWhenEncoderStreamAvailable(removedListener);

            encoderStream = (EmbeddedQuicStreamChannel) parent.createStream(QuicStreamType.UNIDIRECTIONAL,
                    new ChannelOutboundHandlerAdapter()).get();
            attributes.encoderStream(encoderStream);

            assertEquals(0, removed.get());
            assertEquals(1, kept.get());
        } finally {
            if (encoderStream != null) {
                encoderStream.finishAndReleaseAll();
            }
            parent.finishAndReleaseAll();
        }
    }
}
