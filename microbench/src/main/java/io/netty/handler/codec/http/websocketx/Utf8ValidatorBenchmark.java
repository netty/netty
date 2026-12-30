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
package io.netty.handler.codec.http.websocketx;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.microbench.util.AbstractMicrobenchmark;
import io.netty.util.CharsetUtil;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

@State(Scope.Benchmark)
@Fork(2)
@Warmup(iterations = 5, time = 1)
@Measurement(iterations = 5, time = 1)
public class Utf8ValidatorBenchmark extends AbstractMicrobenchmark {

    public enum Payload {
        // JSON messages, all ASCII
        ASCII("{\"id\":12345,\"user\":\"some user name\",\"tags\":[\"a\",\"bb\",\"ccc\"],\"active\":true},"),
        // Mostly ASCII with the odd accented letter, like European text
        MOSTLY_ASCII("{\"city\":\"Zürich\",\"note\":\"crème brûlée is on the menu again\",\"n\":42},"),
        // Every code point is 3 bytes long
        CJK("こんにちは世界、今日はいい天気ですね。ネッティーはとても速いです。");

        final String text;

        Payload(String text) {
            this.text = text;
        }
    }

    @Param
    public Payload payload;

    @Param({ "128", "1024", "16384" })
    public int size;

    @Param({ "true", "false" })
    public boolean direct;

    private ByteBuf buffer;
    private Utf8Validator validator;

    @Setup
    public void setup() {
        byte[] unit = payload.text.getBytes(CharsetUtil.UTF_8);
        ByteBufAllocator alloc = ByteBufAllocator.DEFAULT;
        buffer = direct ? alloc.directBuffer(size + unit.length) : alloc.heapBuffer(size + unit.length);
        while (buffer.readableBytes() < size) {
            buffer.writeBytes(unit);
        }
        validator = new Utf8Validator();
    }

    @TearDown
    public void tearDown() {
        buffer.release();
    }

    @Benchmark
    public Utf8Validator check() {
        validator.check(buffer);
        validator.finish();
        return validator;
    }
}
