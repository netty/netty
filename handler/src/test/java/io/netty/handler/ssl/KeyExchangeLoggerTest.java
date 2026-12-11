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
package io.netty.handler.ssl;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalAddress;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import io.netty.channel.local.LocalServerChannel;
import io.netty.handler.logging.LogLevel;
import io.netty.pkitesting.CertificateBuilder;
import io.netty.pkitesting.X509Bundle;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.MockTicker;
import io.netty.util.concurrent.Ticker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SNIHostName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

@Isolated("Replaces the static KeyExchangeLogger instance and configuration")
public class KeyExchangeLoggerTest {
    private static final long INTERVAL = TimeUnit.MINUTES.toNanos(5);

    private final MockTicker ticker = Ticker.newMockTicker();
    private final List<String> messages = new CopyOnWriteArrayList<>();
    private final KeyExchangeLogger.Sink sink = new KeyExchangeLogger.Sink() {
        @Override
        public boolean isEnabled() {
            return true;
        }

        @Override
        public void log(String message) {
            messages.add(message);
        }
    };

    private KeyExchangeLogger previousInstance;
    private boolean previousEnabled;
    private LogLevel previousLevel;

    @BeforeEach
    void setUp() {
        previousEnabled = KeyExchangeLogger.isLoggingEnabled();
        previousLevel = KeyExchangeLogger.logLevel();
    }

    @AfterEach
    void tearDown() {
        KeyExchangeLogger.setLoggingEnabled(previousEnabled);
        KeyExchangeLogger.setLogLevel(previousLevel);
        if (previousInstance != null) {
            KeyExchangeLogger.setInstance(previousInstance);
        }
    }

    private KeyExchangeLogger newLogger() {
        return new KeyExchangeLogger(ticker, sink, INTERVAL, 25);
    }

    /**
     * Returns a logger that has already logged its first report, so following reports are batched.
     */
    private KeyExchangeLogger newBatchingLogger() {
        KeyExchangeLogger logger = newLogger();
        logger.record(peer(1), "TLSv1.3", "X25519");
        assertThat(messages).hasSize(1);
        messages.clear();
        return logger;
    }

    private KeyExchangeLogger installLogger() {
        KeyExchangeLogger logger = newLogger();
        previousInstance = KeyExchangeLogger.setInstance(logger);
        return logger;
    }

    private static InetSocketAddress peer(int port) {
        return InetSocketAddress.createUnresolved("peer.example.com", port);
    }

    private static int countEntries(String message) {
        int count = 0;
        int idx = 0;
        while ((idx = message.indexOf("peer=", idx)) != -1) {
            count++;
            idx++;
        }
        return count;
    }

    @Test
    void isPostQuantum() {
        assertThat(KeyExchangeLogger.isPostQuantum("X25519MLKEM768")).isTrue();
        assertThat(KeyExchangeLogger.isPostQuantum("x25519mlkem768")).isTrue();
        assertThat(KeyExchangeLogger.isPostQuantum("SecP256r1MLKEM768")).isTrue();
        assertThat(KeyExchangeLogger.isPostQuantum("SecP384r1MLKEM1024")).isTrue();
        assertThat(KeyExchangeLogger.isPostQuantum("MLKEM768")).isTrue();
        assertThat(KeyExchangeLogger.isPostQuantum("X25519Kyber768Draft00")).isTrue();

        assertThat(KeyExchangeLogger.isPostQuantum("X25519")).isFalse();
        assertThat(KeyExchangeLogger.isPostQuantum("P-256")).isFalse();
        assertThat(KeyExchangeLogger.isPostQuantum("X448")).isFalse();
        assertThat(KeyExchangeLogger.isPostQuantum("")).isFalse();
        assertThat(KeyExchangeLogger.isPostQuantum(null)).isFalse();
    }

    @Test
    void firstReportIsLoggedImmediately() {
        KeyExchangeLogger logger = newLogger();
        logger.record(peer(443), "TLSv1.2", "X25519");

        assertThat(messages).hasSize(1);
        assertThat(messages.get(0))
                .contains("1 TLS handshake")
                .contains("peer.example.com")
                .contains("443")
                .contains("TLSv1.2")
                .contains("X25519");
        assertThat(countEntries(messages.get(0))).isEqualTo(1);
    }

    @Test
    void missingPeerAndGroupAreFormatted() {
        KeyExchangeLogger logger = newLogger();
        logger.record(null, null, null);
        assertThat(messages).hasSize(1);
        assertThat(countEntries(messages.get(0))).isEqualTo(1);
        assertThat(messages.get(0)).contains("group=none");
    }

    @Test
    void reportsWithinIntervalAreBatched() {
        KeyExchangeLogger logger = newBatchingLogger();

        ticker.advance(1, TimeUnit.MINUTES);
        logger.record(peer(2), "TLSv1.3", "X25519");
        logger.record(peer(3), "TLSv1.2", "P-256");
        ticker.advance(TimeUnit.MINUTES.toNanos(4) - 1, TimeUnit.NANOSECONDS);
        logger.record(peer(4), "TLSv1.3", "X448");
        assertThat(messages).isEmpty();

        // The first report at the deadline logs the batch, including itself.
        ticker.advance(1, TimeUnit.NANOSECONDS);
        logger.record(peer(5), "TLSv1.3", "X25519");
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0)).contains("4 TLS handshake");
        assertThat(countEntries(messages.get(0))).isEqualTo(4);
    }

    @Test
    void deadlineIsRelativeToLastLog() {
        KeyExchangeLogger logger = newBatchingLogger();

        // After a quiet period, the next report is logged immediately.
        ticker.advance(6, TimeUnit.MINUTES);
        logger.record(peer(2), "TLSv1.3", "X25519");
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0)).contains("1 TLS handshake");

        // The next deadline is 5 minutes after that log, not 10 minutes after the start.
        ticker.advance(4, TimeUnit.MINUTES);
        logger.record(peer(3), "TLSv1.3", "X25519");
        assertThat(messages).hasSize(1);
        ticker.advance(1, TimeUnit.MINUTES);
        logger.record(peer(4), "TLSv1.3", "X25519");
        assertThat(messages).hasSize(2);
        assertThat(messages.get(1)).contains("2 TLS handshake");
    }

    @Test
    void sampleIsBounded() {
        KeyExchangeLogger logger = newBatchingLogger();
        for (int i = 0; i < 1000; i++) {
            logger.record(peer(i), "TLSv1.3", "X25519");
        }
        assertThat(messages).isEmpty();
        ticker.advance(INTERVAL, TimeUnit.NANOSECONDS);
        logger.record(peer(1000), "TLSv1.3", "X25519");
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0)).contains("1001 TLS handshake");
        assertThat(countEntries(messages.get(0))).isEqualTo(25);
    }

    @Test
    void sampleIsRandom() {
        // With 1000 reports and a sample of 25, the chance that all samples are the first 25 is negligible.
        KeyExchangeLogger logger = newBatchingLogger();
        for (int i = 0; i < 1000; i++) {
            logger.record(peer(10000 + i), "TLSv1.3", "X25519");
        }
        logger.drain();
        assertThat(messages).hasSize(1);
        boolean foundLate = false;
        for (int i = 25; i < 1000; i++) {
            if (messages.get(0).contains(":" + (10000 + i))) {
                foundLate = true;
                break;
            }
        }
        assertThat(foundLate).isTrue();
    }

    @Test
    void drainOfEmptyBatchLogsNothing() {
        KeyExchangeLogger logger = newBatchingLogger();
        logger.drain();
        assertThat(messages).isEmpty();
    }

    @Test
    void concurrentReportsAreAllCounted() throws Exception {
        KeyExchangeLogger logger = newBatchingLogger();
        int threads = 4;
        int perThread = 10000;
        runConcurrently(threads, () -> {
            for (int i = 0; i < perThread; i++) {
                logger.record(peer(i), "TLSv1.3", "X25519");
            }
        });
        assertThat(messages).isEmpty();
        logger.drain();
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0)).contains(threads * perThread + " TLS handshake");
        assertThat(countEntries(messages.get(0))).isEqualTo(25);
    }

    @Test
    void concurrentReportsAfterDeadlineLogOnce() throws Exception {
        KeyExchangeLogger logger = newBatchingLogger();
        ticker.advance(INTERVAL, TimeUnit.NANOSECONDS);
        // All threads see the deadline as passed, but only the one that wins the CAS logs.
        runConcurrently(4, () -> {
            for (int i = 0; i < 1000; i++) {
                logger.record(peer(i), "TLSv1.3", "X25519");
            }
        });
        assertThat(messages).hasSize(1);
    }

    private static void runConcurrently(int threads, Runnable task) throws InterruptedException {
        CountDownLatch start = new CountDownLatch(1);
        List<Thread> workers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            Thread worker = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                task.run();
            });
            worker.start();
            workers.add(worker);
        }
        start.countDown();
        for (Thread worker : workers) {
            worker.join();
        }
    }

    @Test
    void loggingFailureDoesNotPropagate() {
        AtomicInteger attempts = new AtomicInteger();
        KeyExchangeLogger logger = new KeyExchangeLogger(ticker, new KeyExchangeLogger.Sink() {
            @Override
            public boolean isEnabled() {
                return true;
            }

            @Override
            public void log(String message) {
                attempts.incrementAndGet();
                throw new IllegalStateException("logging failed");
            }
        }, INTERVAL, 25);

        logger.record(peer(1), "TLSv1.3", "X25519");
        assertThat(attempts).hasValue(1);

        ticker.advance(INTERVAL, TimeUnit.NANOSECONDS);
        logger.record(peer(2), "TLSv1.3", "X25519");
        assertThat(attempts).hasValue(2);
    }

    @Test
    void reportSkipsPostQuantumGroups() {
        installLogger();
        KeyExchangeLogger.report(peer(1), "TLSv1.3", "X25519MLKEM768");
        assertThat(messages).isEmpty();

        KeyExchangeLogger.report(peer(1), "TLSv1.3", "X25519");
        assertThat(messages).hasSize(1);
    }

    @Test
    void reportDoesNothingWhenDisabled() {
        installLogger();
        KeyExchangeLogger.setLoggingEnabled(false);
        assertThat(KeyExchangeLogger.isEnabled()).isFalse();
        KeyExchangeLogger.report(peer(1), "TLSv1.2", "X25519");
        assertThat(messages).isEmpty();

        KeyExchangeLogger.setLoggingEnabled(true);
        assertThat(KeyExchangeLogger.isEnabled()).isTrue();
        KeyExchangeLogger.report(peer(1), "TLSv1.2", "X25519");
        assertThat(messages).hasSize(1);
    }

    @Test
    void logLevelConfiguration() {
        KeyExchangeLogger.setLogLevel(LogLevel.INFO);
        assertThat(KeyExchangeLogger.logLevel()).isEqualTo(LogLevel.INFO);
        assertThatThrownBy(() -> KeyExchangeLogger.setLogLevel(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void parseLogLevel() {
        assertThat(KeyExchangeLogger.parseLogLevel(null)).isEqualTo(LogLevel.WARN);
        assertThat(KeyExchangeLogger.parseLogLevel("")).isEqualTo(LogLevel.WARN);
        assertThat(KeyExchangeLogger.parseLogLevel("bogus")).isEqualTo(LogLevel.WARN);
        assertThat(KeyExchangeLogger.parseLogLevel("info")).isEqualTo(LogLevel.INFO);
        assertThat(KeyExchangeLogger.parseLogLevel(" DEBUG ")).isEqualTo(LogLevel.DEBUG);
        assertThat(KeyExchangeLogger.parseLogLevel("ERROR")).isEqualTo(LogLevel.ERROR);
    }

    static boolean isOpenSslAvailable() {
        return OpenSsl.isAvailable();
    }

    static boolean isX25519MLKEM768Available() {
        return PkiTestingTlsTest.isX25519MLKEM768Available();
    }

    @EnabledIf("isOpenSslAvailable")
    @ParameterizedTest
    @ValueSource(strings = { "TLSv1.2", "TLSv1.3" })
    void sslHandlerReportsClassicalKeyExchange(String protocol) throws Exception {
        if ("TLSv1.3".equals(protocol)) {
            assumeThat(OpenSsl.isTlsv13Supported()).as("TLSv1.3 supported").isTrue();
        }
        KeyExchangeLogger logger = installLogger();
        // Log the first report, so the reports of the handshake are batched.
        logger.record(peer(1), "TLSv1.3", "X25519");
        messages.clear();

        // TLSv1.2 requires the curve of the ECDSA certificate to be a supported group as well.
        handshake(protocol, new String[] { "x25519", "secp256r1" });

        logger.drain();
        assertThat(messages).hasSize(1);
        // Both the client and the server report the handshake.
        assertThat(messages.get(0)).contains("2 TLS handshake").contains(protocol).contains("X25519");
        assertThat(countEntries(messages.get(0))).isEqualTo(2);
    }

    @EnabledIf("isX25519MLKEM768Available")
    @Test
    void sslHandlerDoesNotReportPostQuantumKeyExchange() throws Exception {
        KeyExchangeLogger logger = installLogger();
        handshake("TLSv1.3", new String[] { "X25519MLKEM768" });
        logger.drain();
        assertThat(messages).isEmpty();
    }

    private static void handshake(String protocol, String[] groups) throws Exception {
        X509Bundle cert = new CertificateBuilder()
                .algorithm(CertificateBuilder.Algorithm.ecp256)
                .setIsCertificateAuthority(true)
                .subject("CN=localhost")
                .buildSelfSigned();
        SslContext serverContext = SslContextBuilder.forServer(cert.toKeyManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .protocols(protocol)
                .option(OpenSslContextOption.GROUPS, groups.clone())
                .build();
        SslContext clientContext = SslContextBuilder.forClient()
                .trustManager(cert.toTrustManagerFactory())
                .sslProvider(SslProvider.OPENSSL)
                .serverName(new SNIHostName("localhost"))
                .protocols(protocol)
                .option(OpenSslContextOption.GROUPS, groups.clone())
                .build();

        MultiThreadIoEventLoopGroup group = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
        LocalAddress serverAddress = new LocalAddress(KeyExchangeLoggerTest.class);
        AtomicReference<SslHandler> serverHandler = new AtomicReference<>();
        CountDownLatch serverInitialized = new CountDownLatch(1);
        Channel serverChannel = null;
        Channel clientChannel = null;
        try {
            serverChannel = new ServerBootstrap()
                    .channel(LocalServerChannel.class)
                    .group(group)
                    .childHandler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            SslHandler handler = serverContext.newHandler(ch.alloc());
                            serverHandler.set(handler);
                            ch.pipeline().addLast(handler);
                            serverInitialized.countDown();
                        }
                    })
                    .bind(serverAddress).sync().channel();

            AtomicReference<SslHandler> clientHandler = new AtomicReference<>();
            clientChannel = new Bootstrap()
                    .channel(LocalChannel.class)
                    .group(group)
                    .handler(new ChannelInitializer<Channel>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            SslHandler handler = clientContext.newHandler(ch.alloc(), "localhost", 0);
                            clientHandler.set(handler);
                            ch.pipeline().addLast(handler);
                        }
                    })
                    .connect(serverAddress).sync().channel();

            Future<Channel> clientHandshake = clientHandler.get().handshakeFuture();
            clientHandshake.sync();
            serverInitialized.await();
            serverHandler.get().handshakeFuture().sync();
            // The handshake futures are completed before SslHandler reports the key exchange, so wait until the
            // (single) event loop has finished processing the handshakes.
            clientChannel.eventLoop().submit(() -> { }).sync();
        } finally {
            if (clientChannel != null) {
                clientChannel.close().sync();
            }
            if (serverChannel != null) {
                serverChannel.close().sync();
            }
            group.shutdownGracefully(10, 1000, TimeUnit.MILLISECONDS).syncUninterruptibly();
            ReferenceCountUtil.release(clientContext);
            ReferenceCountUtil.release(serverContext);
        }
    }
}
