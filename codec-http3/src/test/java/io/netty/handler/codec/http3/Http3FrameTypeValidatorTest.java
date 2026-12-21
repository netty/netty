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
package io.netty.handler.codec.http3;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertThrows;

public abstract class Http3FrameTypeValidatorTest {

    protected abstract long[] invalidFramesTypes();
    protected abstract long[] validFrameTypes();

    protected abstract Http3FrameTypeValidator newValidator();

    @Test
    public void testValidFrameTypes() throws Exception {
        for (long validFrameType: validFrameTypes()) {
            newValidator().validate(validFrameType, true);
        }
    }

    @Test
    public void testInvalidFrameTypes() {
        for (long invalidFrameType: invalidFramesTypes()) {
            assertThrows(Http3Exception.class, () -> newValidator().validate(invalidFrameType, true));
        }
    }

    // Frame types are 62-bit integers. A type above Integer.MAX_VALUE is unknown, and must not be mistaken for the
    // known frame type that equals its low 32 bits.
    @Test
    public void testLargeFrameTypesAreAllowed() throws Exception {
        for (long[] types : new long[][] { invalidFramesTypes(), validFrameTypes() }) {
            for (long type : types) {
                newValidator().validate((1L << 32) + type, true);
                newValidator().validate((1L << 32) + type, false);
            }
        }
    }
}
