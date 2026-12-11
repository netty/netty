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

import io.netty.handler.logging.LogLevel;
import io.netty.util.AsciiString;
import io.netty.util.concurrent.Ticker;
import io.netty.util.internal.ObjectUtil;
import io.netty.util.internal.SystemPropertyUtil;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.net.SocketAddress;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Logs TLS (and TLS-like, e.g. QUIC) handshakes that used a discouraged key exchange algorithm,
 * e.g. an algorithm that isn't safe from cryptographically relevant quantum computers.
 * <p>
 * Handshakes are not logged individually. Instead, they are counted, and a uniformly random sample of at most
 * {@value #DEFAULT_SAMPLE_SIZE} of them is logged in a single message, at most once every 5 minutes.
 * The message is logged by the thread that reports the first handshake after the 5 minutes have passed, so handshakes
 * reported before a quiet period are only logged once the next handshake is reported.
 * <p>
 * The messages are logged through a logger named after this class, at {@link LogLevel#WARN} by default. This can be
 * configured with the following system properties, or programmatically via {@link #setLoggingEnabled(boolean)} and
 * {@link #setLogLevel(LogLevel)}:
 * <ul>
 *     <li>{@value #PROP_ENABLED} - set to {@code false} to disable the logging. Defaults to {@code true}.</li>
 *     <li>{@value #PROP_LEVEL} - the {@link LogLevel} to log at. Defaults to {@code WARN}.</li>
 * </ul>
 * <p>
 * This class is mainly intended to be used by Netty's own TLS implementations, which call
 * {@link #report(SocketAddress, String, String)} once a handshake has completed.
 */
public final class KeyExchangeLogger {
    private static final InternalLogger logger = InternalLoggerFactory.getInstance(KeyExchangeLogger.class);

    static final String PROP_ENABLED = "io.netty.handler.ssl.keyExchangeLogEnabled";
    static final String PROP_LEVEL = "io.netty.handler.ssl.keyExchangeLogLevel";
    static final long DEFAULT_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(5);
    static final int DEFAULT_SAMPLE_SIZE = 25;

    private static volatile boolean loggingEnabled = SystemPropertyUtil.getBoolean(PROP_ENABLED, true);
    private static volatile LogLevel logLevel = parseLogLevel(SystemPropertyUtil.get(PROP_LEVEL));
    private static volatile KeyExchangeLogger instance = new KeyExchangeLogger(
            Ticker.systemTicker(), new LoggerSink(), DEFAULT_INTERVAL_NANOS, DEFAULT_SAMPLE_SIZE);

    static {
        if (logger.isDebugEnabled()) {
            logger.debug("-D{}: {}", PROP_ENABLED, loggingEnabled);
            logger.debug("-D{}: {}", PROP_LEVEL, logLevel);
        }
    }

    /**
     * Returns {@code true} if the given named group is a (hybrid) post-quantum key exchange group, like
     * {@code X25519MLKEM768}.
     *
     * @param namedGroup the name of the group, as returned by {@link OpenSslSession#getNamedGroup()}. May be
     *                   {@code null}.
     * @return {@code true} if the group is post-quantum secure.
     */
    public static boolean isPostQuantum(String namedGroup) {
        return namedGroup != null &&
                (AsciiString.containsIgnoreCase(namedGroup, "MLKEM") ||
                        AsciiString.containsIgnoreCase(namedGroup, "Kyber"));
    }

    /**
     * Returns {@code true} if handshakes without a post-quantum key exchange will be logged, which means the logging
     * is enabled and the logger is enabled at the configured {@link #logLevel()}.
     * This can be used to avoid computing the arguments for {@link #report(SocketAddress, String, String)}.
     */
    public static boolean isEnabled() {
        return loggingEnabled && instance.sink.isEnabled();
    }

    /**
     * Returns {@code true} if the logging is enabled, regardless of the configuration of the logger itself.
     */
    public static boolean isLoggingEnabled() {
        return loggingEnabled;
    }

    /**
     * Enable or disable the logging of handshakes without a post-quantum key exchange.
     * This overrides the {@value #PROP_ENABLED} system property.
     */
    public static void setLoggingEnabled(boolean enabled) {
        loggingEnabled = enabled;
    }

    /**
     * Returns the {@link LogLevel} at which handshakes without a post-quantum key exchange are logged.
     */
    public static LogLevel logLevel() {
        return logLevel;
    }

    /**
     * Set the {@link LogLevel} at which handshakes without a post-quantum key exchange are logged.
     * This overrides the {@value #PROP_LEVEL} system property.
     */
    public static void setLogLevel(LogLevel level) {
        logLevel = ObjectUtil.checkNotNull(level, "level");
    }

    /**
     * Report a completed handshake. If the given named group is not {@linkplain #isPostQuantum(String) post-quantum}
     * and the logging is {@linkplain #isEnabled() enabled}, the handshake is counted and possibly included in the
     * sample of the next log message.
     * <p>
     * Resumed sessions should not be reported, as they do not perform a full key exchange.
     *
     * @param peer the address of the remote peer, or {@code null} if unknown.
     * @param protocol the negotiated protocol, e.g. {@code TLSv1.3}, or {@code null} if unknown.
     * @param namedGroup the group used for the key exchange, or {@code null} if none was used (e.g. a TLSv1.2 RSA key
     *                   exchange) or it is unknown.
     */
    public static void report(SocketAddress peer, String protocol, String namedGroup) {
        if (isEnabled() && !isPostQuantum(namedGroup)) {
            instance.record(peer, protocol, namedGroup);
        }
    }

    static LogLevel parseLogLevel(String value) {
        if (value != null) {
            String trimmed = value.trim();
            if (!trimmed.isEmpty()) {
                try {
                    return LogLevel.valueOf(trimmed.toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException e) {
                    logger.warn("Unknown log level -D{}={}, using {}", PROP_LEVEL, value, LogLevel.WARN);
                }
            }
        }
        return LogLevel.WARN;
    }

    /**
     * Replace the instance used by the static methods. For testing only.
     *
     * @return the previous instance.
     */
    static KeyExchangeLogger setInstance(KeyExchangeLogger newInstance) {
        KeyExchangeLogger previous = instance;
        instance = ObjectUtil.checkNotNull(newInstance, "newInstance");
        return previous;
    }

    interface Sink {
        boolean isEnabled();

        void log(String message);
    }

    private final Ticker ticker;
    private final Sink sink;
    private final long intervalNanos;
    private final int sampleSize;
    private final AtomicReference<Batch> current;
    // The time after which the next report drains the current batch.
    private final AtomicLong deadlineNanos;

    KeyExchangeLogger(Ticker ticker, Sink sink, long intervalNanos, int sampleSize) {
        this.ticker = ObjectUtil.checkNotNull(ticker, "ticker");
        this.sink = ObjectUtil.checkNotNull(sink, "sink");
        this.intervalNanos = ObjectUtil.checkPositive(intervalNanos, "intervalNanos");
        this.sampleSize = ObjectUtil.checkPositive(sampleSize, "sampleSize");
        current = new AtomicReference<>(new Batch(sampleSize));
        // Allow the first report to be logged right away.
        deadlineNanos = new AtomicLong(ticker.nanoTime());
    }

    void record(SocketAddress peer, String protocol, String namedGroup) {
        Batch batch = current.get();
        long n = batch.count.getAndIncrement();
        // Reservoir sampling (Algorithm R): the n-th entry replaces a random sample with probability size/(n+1).
        if (n < sampleSize) {
            batch.samples.set((int) n, new Entry(peer, protocol, namedGroup));
        } else {
            long j = ThreadLocalRandom.current().nextLong(n + 1);
            if (j < sampleSize) {
                batch.samples.set((int) j, new Entry(peer, protocol, namedGroup));
            }
        }

        // Drain lazily: the first report after the deadline moves the deadline forward, and the thread that wins the
        // CAS drains the batch. This means the last batch before a quiet period is only logged with the next report.
        long now = ticker.nanoTime();
        long deadline = deadlineNanos.get();
        if (now - deadline >= 0 && deadlineNanos.compareAndSet(deadline, now + intervalNanos)) {
            drain();
        }
    }

    /**
     * Log the current batch, if it has any entries. Package-private for testing.
     */
    void drain() {
        Batch batch = current.getAndSet(new Batch(sampleSize));
        // Reports that raced with the swap may be missing from the sample or the count; this is best effort.
        long count = batch.count.get();
        if (count == 0) {
            return;
        }
        StringBuilder sb = new StringBuilder(128 + sampleSize * 64);
        sb.append(count).append(" TLS handshake(s) did not use a post-quantum key exchange since the last report. ")
                .append("Consider enabling a hybrid post-quantum group such as X25519MLKEM768 on both peers. ")
                .append("This message can be disabled with -D").append(PROP_ENABLED).append("=false. ")
                .append("Random sample of the handshakes:");
        for (int i = 0; i < sampleSize; i++) {
            Entry entry = batch.samples.get(i);
            if (entry != null) {
                sb.append("\n\tpeer=").append(entry.peer)
                        .append(", protocol=").append(entry.protocol)
                        .append(", group=").append(entry.namedGroup == null ? "none" : entry.namedGroup);
            }
        }
        try {
            sink.log(sb.toString());
        } catch (Throwable t) {
            // We are called from the handshake path, which must not be affected by logging failures.
            logger.debug("Failed to log the non post-quantum key exchanges", t);
        }
    }

    private static final class Batch {
        final AtomicLong count = new AtomicLong();
        final AtomicReferenceArray<Entry> samples;

        Batch(int sampleSize) {
            samples = new AtomicReferenceArray<>(sampleSize);
        }
    }

    private static final class Entry {
        final SocketAddress peer;
        final String protocol;
        final String namedGroup;

        Entry(SocketAddress peer, String protocol, String namedGroup) {
            this.peer = peer;
            this.protocol = protocol;
            this.namedGroup = namedGroup;
        }
    }

    private static final class LoggerSink implements Sink {
        @Override
        public boolean isEnabled() {
            return logger.isEnabled(logLevel.toInternalLevel());
        }

        @Override
        public void log(String message) {
            logger.log(logLevel.toInternalLevel(), message);
        }
    }
}
