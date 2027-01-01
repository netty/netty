/*
 * Copyright 2021 The Netty Project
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
package io.netty.handler.codec.http.multipart;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.util.CharsetUtil;
import io.netty.util.internal.PlatformDependent;
import org.assertj.core.api.ThrowableAssert;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.File;
import java.io.IOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.SplittableRandom;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIOException;

class HttpDataTest {
    private static final byte[] BYTES = new byte[64];

    @Test
    void testNonEmptyNameMustNotBecomeEmptyAfterCleaning() {
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> new MemoryAttribute(" \r\n\t "));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> new DiskAttribute(" \r\n\t "));
        assertThatExceptionOfType(IllegalArgumentException.class)
                .isThrownBy(() -> new MixedAttribute(" \r\n\t ", 1L));
    }

    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    @ParameterizedTest(name = "{displayName}({0})")
    @MethodSource("data")
    @interface ParameterizedHttpDataTest {
    }

    static HttpData[] data() {
        return new HttpData[]{
                new MemoryAttribute("test", 10),
                new MemoryFileUpload("test", "", "text/plain", null, CharsetUtil.UTF_8, 10),
                new MixedAttribute("test", 10, -1),
                new MixedFileUpload("test", "", "text/plain", null, CharsetUtil.UTF_8, 10, -1),
                new DiskAttribute("test", 10),
                new DiskFileUpload("test", "", "text/plain", null, CharsetUtil.UTF_8, 10)
        };
    }

    @BeforeAll
    static void setUp() {
        ThreadLocalRandom.current().nextBytes(BYTES);
    }

    @ParameterizedHttpDataTest
    void testAddContentEmptyBuffer(HttpData httpData) throws IOException {
        ByteBuf content = PooledByteBufAllocator.DEFAULT.buffer();
        httpData.addContent(content, false);
        assertThat(content.refCnt()).isEqualTo(0);
    }

    @ParameterizedHttpDataTest
    void testCompletedFlagPreservedAfterRetainDuplicate(HttpData httpData) throws IOException {
        httpData.addContent(Unpooled.wrappedBuffer("foo".getBytes(CharsetUtil.UTF_8)), false);
        assertThat(httpData.isCompleted()).isFalse();
        HttpData duplicate = httpData.retainedDuplicate();
        assertThat(duplicate.isCompleted()).isFalse();
        assertThat(duplicate.release()).isTrue();
        httpData.addContent(Unpooled.wrappedBuffer("bar".getBytes(CharsetUtil.UTF_8)), true);
        assertThat(httpData.isCompleted()).isTrue();
        duplicate = httpData.retainedDuplicate();
        assertThat(duplicate.isCompleted()).isTrue();
        assertThat(duplicate.release()).isTrue();
    }

    @ParameterizedHttpDataTest
    void testSetContentEmptyBufferCompletes(HttpData httpData) throws IOException {
        httpData.setContent(Unpooled.EMPTY_BUFFER);
        assertThat(httpData.isCompleted()).isTrue();
        httpData.delete();
    }

    @Test
    void setContentDistinguishesMissingFileFromEmptyFile(@TempDir Path directory) throws IOException {
        DiskAttribute data = new DiskAttribute("test");
        try {
            Path path = directory.resolve("content");
            assertThatIOException().isThrownBy(() -> data.setContent(path.toFile()));
            assertThat(data.isCompleted()).isFalse();
            assertThat(data.getFile()).isNull();

            data.setContent(Files.createFile(path).toFile());
            assertThat(data.isCompleted()).isTrue();
            assertThat(data.length()).isZero();
        } finally {
            data.release();
        }
    }

    @Test
    void setContentPreservesExistingDataWhenFileIsMissing(@TempDir Path directory) throws IOException {
        DiskAttribute data = new DiskAttribute("test", "previous");
        try {
            File original = data.getFile();
            long size = data.length();
            File missing = directory.resolve("missing").toFile();
            assertThatIOException().isThrownBy(() -> data.setContent(missing));
            assertThat(data.getFile()).isEqualTo(original);
            assertThat(data.length()).isEqualTo(size);
            assertThat(data.getValue()).isEqualTo("previous");
        } finally {
            data.release();
        }
    }

    @Test
    void testAddContentExceedsDefinedSizeDiskFileUpload() {
        doTestAddContentExceedsSize(
                new DiskFileUpload("test", "", "application/json", null, CharsetUtil.UTF_8, 10),
                "Out of size: 64 > 10");
    }

    @Test
    void testAddContentExceedsDefinedSizeMemoryFileUpload() {
        doTestAddContentExceedsSize(
                new MemoryFileUpload("test", "", "application/json", null, CharsetUtil.UTF_8, 10),
                "Out of size: 64 > 10");
    }

    @ParameterizedHttpDataTest
    void testAddContentExceedsMaxSize(final HttpData httpData) {
        httpData.setMaxSize(10);
        doTestAddContentExceedsSize(httpData, "Size exceed allowed maximum capacity");
    }

    @ParameterizedHttpDataTest
    void testSetContentExceedsDefinedSize(final HttpData httpData) {
        doTestSetContentExceedsSize(httpData, "Out of size: 64 > 10");
    }

    @ParameterizedHttpDataTest
    void testSetContentExceedsMaxSize(final HttpData httpData) {
        httpData.setMaxSize(10);
        doTestSetContentExceedsSize(httpData, "Size exceed allowed maximum capacity");
    }

    private static void doTestAddContentExceedsSize(final HttpData httpData, String expectedMessage) {
        final ByteBuf content = PooledByteBufAllocator.DEFAULT.buffer();
        content.writeBytes(BYTES);

        assertThatExceptionOfType(IOException.class)
                .isThrownBy(new ThrowableAssert.ThrowingCallable() {

                    @Override
                    public void call() throws Throwable {
                        httpData.addContent(content, false);
                    }
                })
                .withMessage(expectedMessage);

        assertThat(content.refCnt()).isEqualTo(0);
    }

    private static void doTestSetContentExceedsSize(final HttpData httpData, String expectedMessage) {
        final ByteBuf content = PooledByteBufAllocator.DEFAULT.buffer();
        content.writeBytes(BYTES);

        assertThatExceptionOfType(IOException.class)
                .isThrownBy(new ThrowableAssert.ThrowingCallable() {

                    @Override
                    public void call() throws Throwable {
                        httpData.setContent(content);
                    }
                })
                .withMessage(expectedMessage);

        assertThat(content.refCnt()).isEqualTo(0);
    }
}
