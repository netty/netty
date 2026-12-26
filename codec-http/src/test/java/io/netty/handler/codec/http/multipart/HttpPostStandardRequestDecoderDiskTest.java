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
package io.netty.handler.codec.http.multipart;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.DefaultLastHttpContent;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.multipart.HttpPostRequestDecoder.ErrorDataDecoderException;
import io.netty.handler.codec.http.multipart.HttpPostRequestDecoder.TooManyFormFieldsException;
import io.netty.util.CharsetUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tests for url-encoded values that are written to disk. These must not be loaded onto the heap in one piece when the
 * field completes.
 */
class HttpPostStandardRequestDecoderDiskTest {
    private static final byte[] HEX = "0123456789abcdefABCDEF".getBytes(CharsetUtil.US_ASCII);
    // size of the chunks the decoder reads back from disk
    private static final int DECODE_CHUNK_SIZE = 8192;

    private final HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/");

    @Test
    void largeValueWithEscapesAcrossChunkBoundaries() throws IOException {
        Random random = new Random(0);
        byte[] expected = new byte[200000];
        random.nextBytes(expected);
        byte[] encoded = encode(expected, random);

        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostStandardRequestDecoder decoder = new HttpPostStandardRequestDecoder(factory, request);
        try {
            byte[] body = concat(ascii("a="), encoded, ascii("&b=%41%2b+c"));
            // odd chunk size so that escapes are also split across http chunks
            offerChunked(decoder, body, 4099);

            List<InterfaceHttpData> datas = decoder.getBodyHttpDatas();
            assertEquals(2, datas.size());
            Attribute a = (Attribute) datas.get(0);
            assertEquals("a", a.getName());
            assertTrue(a.isCompleted());
            assertFalse(a.isInMemory());
            assertEquals(expected.length, a.length());
            assertArrayEquals(expected, readFile(a.getFile()));

            Attribute b = (Attribute) datas.get(1);
            assertEquals("b", b.getName());
            assertArrayEquals(ascii("A+ c"), readFile(b.getFile()));
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    @ParameterizedTest
    @ValueSource(ints = { DECODE_CHUNK_SIZE - 3, DECODE_CHUNK_SIZE - 2, DECODE_CHUNK_SIZE - 1, DECODE_CHUNK_SIZE,
            DECODE_CHUNK_SIZE + 1 })
    void escapeAtDecodeChunkBoundary(int prefixLength) throws IOException {
        byte[] prefix = new byte[prefixLength];
        Arrays.fill(prefix, (byte) 'x');
        byte[] body = concat(ascii("a="), prefix, ascii("%41%4a+%2B"));

        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostStandardRequestDecoder decoder = new HttpPostStandardRequestDecoder(factory, request);
        try {
            offerChunked(decoder, body, 1000);
            Attribute a = (Attribute) decoder.getBodyHttpData("a");
            assertArrayEquals(concat(prefix, ascii("AJ +")), readFile(a.getFile()));
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    @Test
    void invalidEscapeAtDecodeChunkBoundary() {
        // suffix -> offset of the invalid escape in the suffix
        String[] suffixes = { "%", "%4", "%zz", "%4z", "%%41", "%4%41", "%41%", "%41%4", "%41%z1" };
        int[] offsets = { 0, 0, 0, 0, 0, 0, 3, 3, 3 };
        for (int prefixLength = DECODE_CHUNK_SIZE - 6; prefixLength <= DECODE_CHUNK_SIZE + 1; prefixLength++) {
            for (int i = 0; i < suffixes.length; i++) {
                for (boolean trailingField : new boolean[] { false, true }) {
                    byte[] prefix = new byte[prefixLength];
                    Arrays.fill(prefix, (byte) 'x');
                    byte[] body = concat(ascii("a="), prefix, ascii(suffixes[i]),
                            trailingField ? ascii("&b=c") : new byte[0]);
                    String expected = "Invalid hex byte at index '" + (prefixLength + offsets[i]) + "' in ";

                    // in-memory path
                    HttpPostStandardRequestDecoder memory =
                            new HttpPostStandardRequestDecoder(new DefaultHttpDataFactory(false), request);
                    try {
                        ErrorDataDecoderException e = offer(memory, body);
                        assertNotNull(e);
                        assertTrue(e.getMessage().startsWith(expected + "string: '"), e.getMessage());
                    } finally {
                        destroyInMemoryDecoder(memory);
                    }

                    // disk path
                    NoMaterializeFactory factory = new NoMaterializeFactory();
                    HttpPostStandardRequestDecoder disk = new HttpPostStandardRequestDecoder(factory, request);
                    try {
                        ErrorDataDecoderException e = offer(disk, body);
                        assertNotNull(e);
                        assertEquals(expected + "attribute: 'a'", e.getMessage());
                    } finally {
                        disk.destroy();
                    }
                    factory.assertAllReleased();
                }
            }
        }
    }

    @Test
    void tooManyFieldsAfterDiskDecode() {
        byte[] value = new byte[20000];
        Arrays.fill(value, (byte) 'x');
        final byte[] body = concat(ascii("a="), value, ascii("&b="), value, ascii("&c="), value);

        NoMaterializeFactory factory = new NoMaterializeFactory();
        final HttpPostStandardRequestDecoder decoder = new HttpPostStandardRequestDecoder(
                factory, request, CharsetUtil.UTF_8, 1, HttpPostRequestDecoder.DEFAULT_MAX_BUFFERED_BYTES);
        try {
            assertThrows(TooManyFormFieldsException.class, new Executable() {
                @Override
                public void execute() {
                    offerChunked(decoder, body, 4096);
                }
            });
            // the partial data exposed after the failure must be the live, decoded attribute
            InterfaceHttpData partial = decoder.currentPartialHttpData();
            assertNotNull(partial);
            assertEquals("b", partial.getName());
            assertEquals(1, partial.refCnt());
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    @Test
    void maxLimitStillApplies() {
        byte[] prefix = new byte[20000];
        Arrays.fill(prefix, (byte) 'x');
        final byte[] body = concat(ascii("a="), prefix);

        NoMaterializeFactory factory = new NoMaterializeFactory();
        factory.setMaxLimit(10000);
        final HttpPostStandardRequestDecoder decoder = new HttpPostStandardRequestDecoder(factory, request);
        try {
            ErrorDataDecoderException e = assertThrows(ErrorDataDecoderException.class, new Executable() {
                @Override
                public void execute() {
                    offerChunked(decoder, body, 4096);
                }
            });
            assertInstanceOf(IOException.class, e.getCause());
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    @Test
    void emptyValueOnDisk() throws IOException {
        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostStandardRequestDecoder decoder = new HttpPostStandardRequestDecoder(factory, request);
        try {
            offerChunked(decoder, ascii("a=&b=%41"), 1);
            Attribute a = (Attribute) decoder.getBodyHttpData("a");
            assertEquals(0, a.length());
            Attribute b = (Attribute) decoder.getBodyHttpData("b");
            assertArrayEquals(ascii("A"), readFile(b.getFile()));
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    @Test
    void diskMatchesMemory() throws IOException {
        String[] inputs = {
                "a=b",
                "a=b&c=d",
                "a=%41%42%43&b=+++&c=%2b%2B",
                "a=%E2%82%AC+%C3%A9t%C3%A9&b=",
                "a=&b=&c=x",
                "a=b%26c%3Dd&e=f%25",
                "%61=%62&%63=%64",
                "a=b\r\n",
                "a=b%20c\n",
                "a=%4",
                "a=%zz&b=c",
                "a=x%",
        };
        for (String input : inputs) {
            byte[] bytes = ascii(input);
            for (int chunkSize = 1; chunkSize <= bytes.length; chunkSize++) {
                compareWithMemory(bytes, new DefaultHttpDataFactory(true), chunkSize);
                compareWithMemory(bytes, new DefaultHttpDataFactory(2), chunkSize);
            }
        }
    }

    @Test
    void partialDataKeepsIdentity() throws IOException {
        Random random = new Random(1);
        byte[] expected = new byte[3 * DECODE_CHUNK_SIZE];
        random.nextBytes(expected);
        byte[] body = concat(ascii("a="), encode(expected, random), ascii("&b=c"));

        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostStandardRequestDecoder decoder = new HttpPostStandardRequestDecoder(factory, request);
        try {
            int split = body.length / 2;
            assertNull(offer(decoder, body, 0, split, false));
            InterfaceHttpData partial = decoder.currentPartialHttpData();
            assertNotNull(partial);
            assertEquals("a", partial.getName());

            assertNull(offer(decoder, body, split, body.length - split, true));
            Attribute a = (Attribute) decoder.getBodyHttpData("a");
            assertSame(partial, a);
            assertEquals(1, a.refCnt());
            assertTrue(a.isCompleted());
            assertEquals(expected.length, a.length());
            assertArrayEquals(expected, readFile(a.getFile()));
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    @Test
    void noFilesLeftBehind(@TempDir File dir) throws IOException {
        Random random = new Random(2);
        byte[] large = new byte[3 * DECODE_CHUNK_SIZE];
        random.nextBytes(large);
        byte[] encodedLarge = encode(large, random);
        // spills to disk when received, but is small enough for memory once decoded
        byte[] encodedSmall = ascii("%41%42%43%44%45%46%47%48%49%4a%4b%4c");
        byte[][] bodies = {
                concat(ascii("a="), encodedLarge, ascii("&b="), encodedSmall, ascii("&c=d")),
                concat(ascii("a="), encodedLarge, ascii("%zz")),
        };
        for (int i = 0; i < bodies.length; i++) {
            byte[] body = bodies[i];
            boolean valid = i == 0;
            for (boolean mixed : new boolean[] { false, true }) {
                DefaultHttpDataFactory factory = mixed ? new DefaultHttpDataFactory(16) :
                        new DefaultHttpDataFactory(true);
                factory.setBaseDir(dir.getPath());
                HttpPostStandardRequestDecoder decoder = new HttpPostStandardRequestDecoder(factory, request);
                try {
                    ErrorDataDecoderException e = offer(decoder, body);
                    if (valid) {
                        assertNull(e);
                        int onDisk = 0;
                        for (InterfaceHttpData data : decoder.getBodyHttpDatas()) {
                            if (!((Attribute) data).isInMemory()) {
                                onDisk++;
                            }
                        }
                        // no leftover files of the undecoded content or of the temporary decoded content
                        assertEquals(onDisk, dir.list().length);
                        assertArrayEquals(large, ((Attribute) decoder.getBodyHttpData("a")).get());
                        assertArrayEquals(ascii("ABCDEFGHIJKL"), ((Attribute) decoder.getBodyHttpData("b")).get());
                    } else {
                        assertNotNull(e);
                    }
                } finally {
                    decoder.destroy();
                }
                assertEquals(0, dir.list().length, Arrays.toString(dir.list()));
            }
        }
    }

    @Test
    void decodedFileIsOnlyAccessibleByOwner(@TempDir File dir) throws IOException {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        byte[] value = new byte[20000];
        Arrays.fill(value, (byte) 'x');
        byte[] body = concat(ascii("a=%41"), value, ascii("&b="), value);
        for (boolean mixed : new boolean[] { false, true }) {
            DefaultHttpDataFactory factory = mixed ? new DefaultHttpDataFactory(16) :
                    new DefaultHttpDataFactory(true);
            factory.setBaseDir(dir.getPath());
            HttpPostStandardRequestDecoder decoder = new HttpPostStandardRequestDecoder(factory, request);
            try {
                assertNull(offer(decoder, body));
                for (String name : new String[] { "a", "b" }) {
                    Attribute attribute = (Attribute) decoder.getBodyHttpData(name);
                    assertFalse(attribute.isInMemory());
                    assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                            Files.getPosixFilePermissions(attribute.getFile().toPath()), name);
                }
                assertArrayEquals(concat(ascii("A"), value), ((Attribute) decoder.getBodyHttpData("a")).get());
            } finally {
                decoder.destroy();
            }
        }
    }

    @Test
    void valueWithoutEscapesIsNotCopied() throws IOException {
        byte[] value = new byte[20000];
        Arrays.fill(value, (byte) 'x');
        NoMaterializeFactory factory = new NoMaterializeFactory();
        HttpPostStandardRequestDecoder decoder = new HttpPostStandardRequestDecoder(factory, request);
        try {
            // escapes in the first, the middle and the last http chunk of a value
            offerChunked(decoder, concat(ascii("a="), value, ascii("&b=%41"), value, ascii("&c="), value,
                    ascii("+&d="), value, ascii("+"), value, ascii("&e=f")), 4096);
            assertArrayEquals(value, readFile(((Attribute) decoder.getBodyHttpData("a")).getFile()));
            assertArrayEquals(concat(ascii("A"), value),
                    readFile(((Attribute) decoder.getBodyHttpData("b")).getFile()));
            assertArrayEquals(concat(value, ascii(" ")),
                    readFile(((Attribute) decoder.getBodyHttpData("c")).getFile()));
            assertArrayEquals(concat(value, ascii(" "), value),
                    readFile(((Attribute) decoder.getBodyHttpData("d")).getFile()));
            // one temporary attribute each for b, c and d, but none for a and e
            assertEquals(5 + 3, factory.created.size());
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    @Test
    void factoryRemovingByEquals(@TempDir final File dir) {
        final List<HttpData> tracked = new ArrayList<HttpData>();
        HttpDataFactory factory = new DefaultHttpDataFactory(true) {
            @Override
            public Attribute createAttribute(HttpRequest request, String name) {
                Attribute attribute = new DiskAttribute(name, CharsetUtil.UTF_8, dir.getPath(), false);
                tracked.add(attribute);
                return attribute;
            }

            @Override
            public void removeHttpDataFromClean(HttpRequest request, InterfaceHttpData data) {
                tracked.remove(data);
            }

            @Override
            public void cleanRequestHttpData(HttpRequest request) {
                for (HttpData data : tracked) {
                    data.release();
                }
                tracked.clear();
            }
        };
        HttpPostStandardRequestDecoder decoder = new HttpPostStandardRequestDecoder(factory, request);
        List<InterfaceHttpData> datas;
        try {
            assertNull(offer(decoder, ascii("a=%41%42&b=c")));
            datas = new ArrayList<InterfaceHttpData>(decoder.getBodyHttpDatas());
            assertEquals(2, datas.size());
        } finally {
            decoder.destroy();
        }
        for (InterfaceHttpData data : datas) {
            assertEquals(0, data.refCnt(), data.getName());
        }
        assertEquals(0, dir.list().length, Arrays.toString(dir.list()));
    }

    @Test
    void raisedMaxSizeOfPartialDataIsKept() throws IOException {
        byte[] value = new byte[5000];
        Arrays.fill(value, (byte) 'x');
        byte[] body = concat(ascii("a=%41"), value);

        NoMaterializeFactory factory = new NoMaterializeFactory();
        factory.setMaxLimit(100);
        HttpPostStandardRequestDecoder decoder = new HttpPostStandardRequestDecoder(factory, request);
        try {
            assertNull(offer(decoder, body, 0, 30, false));
            ((HttpData) decoder.currentPartialHttpData()).setMaxSize(1000000);
            assertNull(offer(decoder, body, 30, body.length - 30, true));
            assertArrayEquals(concat(ascii("A"), value),
                    readFile(((Attribute) decoder.getBodyHttpData("a")).getFile()));
        } finally {
            decoder.destroy();
        }
        factory.assertAllReleased();
    }

    private void compareWithMemory(byte[] body, HttpDataFactory diskFactory, int chunkSize) throws IOException {
        HttpPostStandardRequestDecoder memory =
                new HttpPostStandardRequestDecoder(new DefaultHttpDataFactory(false), request);
        HttpPostStandardRequestDecoder disk = new HttpPostStandardRequestDecoder(diskFactory, request);
        try {
            for (int i = 0; i < body.length; i += chunkSize) {
                int end = Math.min(body.length, i + chunkSize);
                ErrorDataDecoderException memoryException = offer(memory, body, i, end - i, end == body.length);
                ErrorDataDecoderException diskException = offer(disk, body, i, end - i, end == body.length);
                if (memoryException != null || diskException != null) {
                    assertNotNull(memoryException);
                    assertNotNull(diskException);
                    return;
                }
            }
            List<InterfaceHttpData> m = memory.getBodyHttpDatas();
            List<InterfaceHttpData> d = disk.getBodyHttpDatas();
            assertEquals(m.size(), d.size());
            for (int i = 0; i < m.size(); i++) {
                Attribute ma = (Attribute) m.get(i);
                Attribute da = (Attribute) d.get(i);
                assertEquals(ma.getName(), da.getName());
                assertArrayEquals(ma.get(), da.get());
            }
        } finally {
            destroyInMemoryDecoder(memory);
            disk.destroy();
        }
    }

    private static ErrorDataDecoderException offer(InterfaceHttpPostRequestDecoder decoder, byte[] body) {
        for (int i = 0; i < body.length; i += 4096) {
            int end = Math.min(body.length, i + 4096);
            ErrorDataDecoderException e = offer(decoder, body, i, end - i, end == body.length);
            if (e != null) {
                return e;
            }
        }
        return null;
    }

    /**
     * Destroy a decoder that uses an in-memory factory. If decoding failed part way through a value, the partial
     * attribute is not registered with such a factory and is not released by
     * {@link InterfaceHttpPostRequestDecoder#destroy()}, so release it here.
     */
    private static void destroyInMemoryDecoder(HttpPostStandardRequestDecoder decoder) {
        InterfaceHttpData partial = decoder.currentPartialHttpData();
        decoder.destroy();
        if (partial != null && partial.refCnt() > 0) {
            partial.release();
        }
    }

    private static ErrorDataDecoderException offer(InterfaceHttpPostRequestDecoder decoder, byte[] body,
                                                   int start, int length, boolean last) {
        ByteBuf buf = Unpooled.copiedBuffer(body, start, length);
        HttpContent content = last ? new DefaultLastHttpContent(buf) : new DefaultHttpContent(buf);
        try {
            decoder.offer(content);
            return null;
        } catch (ErrorDataDecoderException e) {
            return e;
        } finally {
            content.release();
        }
    }

    private static void offerChunked(InterfaceHttpPostRequestDecoder decoder, byte[] body, int chunkSize) {
        for (int i = 0; i < body.length; i += chunkSize) {
            int end = Math.min(body.length, i + chunkSize);
            ByteBuf buf = Unpooled.copiedBuffer(body, i, end - i);
            HttpContent content = end == body.length ? new DefaultLastHttpContent(buf) : new DefaultHttpContent(buf);
            try {
                decoder.offer(content);
            } finally {
                content.release();
            }
        }
    }

    /**
     * Percent-encode the given bytes, randomly choosing between literal bytes, escapes with mixed case, and
     * {@code +}.
     */
    private static byte[] encode(byte[] raw, Random random) {
        ByteBuf out = Unpooled.buffer(raw.length * 3);
        for (byte b : raw) {
            boolean safe = b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || b >= '0' && b <= '9';
            if (safe && random.nextBoolean()) {
                out.writeByte(b);
            } else if (b == ' ' && random.nextBoolean()) {
                out.writeByte('+');
            } else {
                out.writeByte('%');
                out.writeByte(hexDigit((b >> 4) & 0xf, random));
                out.writeByte(hexDigit(b & 0xf, random));
            }
        }
        byte[] bytes = new byte[out.readableBytes()];
        out.readBytes(bytes);
        out.release();
        return bytes;
    }

    private static byte hexDigit(int value, Random random) {
        if (value >= 10 && random.nextBoolean()) {
            return HEX[value + 6];
        }
        return HEX[value];
    }

    private static byte[] ascii(String s) {
        return s.getBytes(CharsetUtil.US_ASCII);
    }

    private static byte[] concat(byte[]... parts) {
        int length = 0;
        for (byte[] part : parts) {
            length += part.length;
        }
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] part : parts) {
            System.arraycopy(part, 0, result, offset, part.length);
            offset += part.length;
        }
        return result;
    }

    private static byte[] readFile(File file) throws IOException {
        byte[] bytes = new byte[(int) file.length()];
        InputStream in = new FileInputStream(file);
        try {
            int read = 0;
            while (read < bytes.length) {
                int n = in.read(bytes, read, bytes.length - read);
                if (n == -1) {
                    break;
                }
                read += n;
            }
            assertEquals(bytes.length, read);
            assertEquals(-1, in.read());
        } finally {
            in.close();
        }
        return bytes;
    }

    /**
     * Factory that creates disk attributes which fail if their whole content is loaded onto the heap.
     */
    private static final class NoMaterializeFactory extends DefaultHttpDataFactory {
        private final List<HttpData> created = new ArrayList<HttpData>();
        private final List<HttpData> toClean = new ArrayList<HttpData>();
        private long maxSize = MAXSIZE;

        NoMaterializeFactory() {
            super(true);
        }

        @Override
        public void setMaxLimit(long maxSize) {
            super.setMaxLimit(maxSize);
            this.maxSize = maxSize;
        }

        @Override
        public Attribute createAttribute(HttpRequest request, String name) {
            Attribute attribute = new NoMaterializeAttribute(name, CharsetUtil.UTF_8);
            attribute.setMaxSize(maxSize);
            created.add(attribute);
            toClean.add(attribute);
            return attribute;
        }

        @Override
        public void removeHttpDataFromClean(HttpRequest request, InterfaceHttpData data) {
            // identity check, like DefaultHttpDataFactory
            for (int i = 0; i < toClean.size(); i++) {
                if (toClean.get(i) == data) {
                    toClean.remove(i);
                    return;
                }
            }
        }

        @Override
        public void cleanRequestHttpData(HttpRequest request) {
            for (HttpData data : toClean) {
                if (data.refCnt() > 0) {
                    data.release();
                }
            }
            toClean.clear();
        }

        void assertAllReleased() {
            for (HttpData data : created) {
                assertEquals(0, data.refCnt(), data.getName());
            }
        }
    }

    private static final class NoMaterializeAttribute extends DiskAttribute {
        NoMaterializeAttribute(String name, Charset charset) {
            super(name, charset);
        }

        @Override
        public ByteBuf getByteBuf() {
            throw new AssertionError("Attribute content must not be loaded onto the heap");
        }

        @Override
        public byte[] get() {
            throw new AssertionError("Attribute content must not be loaded onto the heap");
        }

        @Override
        public String getString(Charset encoding) {
            throw new AssertionError("Attribute content must not be loaded onto the heap");
        }

        @Override
        public String getValue() {
            throw new AssertionError("Attribute content must not be loaded onto the heap");
        }

        @Override
        public String toString() {
            return getName();
        }
    }
}
