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
package io.netty.handler.codec.quic;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class QLogConfigurationTest {

    @Test
    public void testRejectsNul() {
        assertThatThrownBy(() -> new QLogConfiguration("/tmp/qlog\0.quic", "title", "description"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("path");
        assertThatThrownBy(() -> new QLogConfiguration("/tmp/qlog.quic", "ti\0tle", "description"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("logTitle");
        assertThatThrownBy(() -> new QLogConfiguration("/tmp/qlog.quic", "title", "descr\0iption"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("logDescription");
    }

    @Test
    public void testAcceptsNonAscii() {
        QLogConfiguration config = new QLogConfiguration(
                "/tmp/qlog-\u00e9.quic", "title-\uD83D\uDE00", "description-\uD83D\uDE80");
        assertThat(config.path()).isEqualTo("/tmp/qlog-\u00e9.quic");
        assertThat(config.logTitle()).isEqualTo("title-\uD83D\uDE00");
        assertThat(config.logDescription()).isEqualTo("description-\uD83D\uDE80");
    }
}
