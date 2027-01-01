/*
 * Copyright 2025 The Netty Project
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
package io.netty.channel.uring;

import io.netty.util.internal.ObjectUtil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Configuration class for an {@link IoUringIoHandler},
 * managing the settings for a {@link RingBuffer} and its io_uring file descriptor.
 *
 * <h3>Option Map</h3>
 * These options are used exclusively during the initialization of the {@link IoUringIoHandler}
 * to configure the associated io_uring instance.
 *
 * <p>
 * The {@link IoUringIoHandlerConfig} class provides the following configurable options:
 * </p>
 *
 * <table border="1" cellspacing="0" cellpadding="6">
 *   <caption>Available Configuration Options</caption>
 *   <thead>
 *     <tr>
 *       <th>Setter Method</th>
 *       <th>Description</th>
 *     </tr>
 *   </thead>
 *   <tbody>
 *     <tr>
 *       <td>{@link IoUringIoHandlerConfig#setRingSize}</td>
 *       <td>Sets the size of the submission queue for the io_uring instance.
 *        <br>
 *        If you want to submit a large number of io_uring requests at once,
 *        it is recommended to properly configure this option.
 *        The default value is 4096, which is sufficient for most scenarios.
 *       </td>
 *     </tr>
 *     <tr>
 *       <td>{@link IoUringIoHandlerConfig#setMaxBoundedWorker}</td>
 *       <td>Defines the maximum number of bounded io_uring worker threads.
 *        <br>
 *        If you extend io_uring-related file operations based on Netty,
 *        it is recommended to properly configure this option.
 *        For more details, refer to the
 *        <a href="https://man7.org/linux/man-pages/man3/io_uring_register_iowq_max_workers.3.html">
 *            manual.
 *        </a>
 *       </td>
 *     </tr>
 *     <tr>
 *       <td>{@link IoUringIoHandlerConfig#setMaxUnboundedWorker}</td>
 *       <td>Defines the maximum number of unbounded io_uring worker threads.
 *        <br>
 *        If you use {@link io.netty.channel.FileRegion} for {@code sendfile}-style transfers in io_uring,
 *        it is recommended to properly configure this option as otherwise you might
 *        end up with an <a href="https://github.com/netty/netty/issues/15125">unexpected number of kernel threads</a>.
 *        <p>When the io_uring transport uses {@code splice(2)} to transfer a
 *        {@link io.netty.channel.DefaultFileRegion} backed by a file opened with {@code O_DIRECT}, support
 *        and the alignment requirements for the file offset and transfer length depend on the kernel and filesystem.
 *        The operation can fail with {@code EINVAL} or the kernel may use buffered I/O instead.
 *        Netty does not retry a failed splice with buffered I/O. Open the file without {@code O_DIRECT}
 *        to avoid direct-I/O restrictions, or read the file explicitly and write the resulting buffers to
 *        the channel to bypass splice.</p>
 *       </td>
 *     </tr>
 *     <tr>
 *       <td>{@link IoUringIoHandlerConfig#setCqSize}</td>
 *       <td>Sets the size of the completionQueue queue for the io_uring instance.
 *        <br>
 *        If your current kernel supports some multishot variants
 *        (such as IORING_RECV_MULTISHOT, IORING_ACCEPT_MULTISHOT) or IORING_RECVSEND_BUNDLE,
 *        and you want to handle more CQEs in a single syscall
 *        it is recommended to properly configure this option.
 *        The default value is twice the ring size, which is sufficient for most scenarios.
 *       </td>
 *     </tr>
 *     <tr>
 *       <td>{@link IoUringIoHandlerConfig#setBufferRingConfig}</td>
 *       <td>
 *         Adds a buffer ring configuration to the list of buffer ring configurations.
 *         It will be used to register the buffer ring for the io_uring instance.
 *       </td>
 *     </tr>
 *     <tr>
 *       <td>{@link IoUringIoHandlerConfig#setSingleIssuer}</td>
 *       <td>
 *         Enable or disable the use of {@code IORING_SETUP_SINGLE_ISSUER}.
 *       </td>
 *     </tr>
 *     <tr>
 *       <td>{@link IoUringIoHandlerConfig#setChannelDrainTimeoutMillis}</td>
 *       <td>Sets the maximum time to wait for Netty channel I/O during shutdown.
 *        <br>
 *        All Netty channels share this timeout. The wait ends as soon as their outstanding I/O completes.
 *        The default value is 1000 ms.
 *       </td>
 *     </tr>
 *     <tr>
 *       <td>{@link IoUringIoHandlerConfig#setCustomHandleDrainTimeoutMillis}</td>
 *       <td>Sets the maximum time to wait for custom handle I/O during shutdown.
 *        <br>
 *        This wait starts after the channel drain phase and ends as soon as all custom handle I/O completes.
 *        The default value is 1000 ms.
 *       </td>
 *     </tr>
 *     <tr>
 *       <td>{@link IoUringIoHandlerConfig#setMinWaitTimeout}</td>
 *       <td>
 *         Wait for a batch of completions for a minimum time before the event loop wakes up, which trades latency
 *         for fewer wakeups. Disabled by default.
 *       </td>
 *     </tr>
 *   </tbody>
 * </table>
 */

public final class IoUringIoHandlerConfig {

    private static final int DEFAULT_DRAIN_TIMEOUT_MILLIS = 1000;

    private int ringSize = IoUring.DEFAULT_RING_SIZE;
    private int cqSize = IoUring.DEFAULT_CQ_SIZE;
    private int maxBoundedWorker;
    private int maxUnboundedWorker;
    private int channelDrainTimeoutMillis = DEFAULT_DRAIN_TIMEOUT_MILLIS;
    private int customHandleDrainTimeoutMillis = DEFAULT_DRAIN_TIMEOUT_MILLIS;
    private Set<IoUringBufferRingConfig> bufferRingConfigs;
    private boolean singleIssuer = true;
    private boolean eventFdPollMultishot = IoUring.isPollAddMultishotEnabled();
    private int minWaitTimeoutMicros;
    private int minWaitBatchSize = 1;

    public IoUringIoHandlerConfig() { }

    private IoUringIoHandlerConfig(IoUringIoHandlerConfig config) {
        this.ringSize = config.ringSize;
        this.cqSize = config.cqSize;
        this.maxBoundedWorker = config.maxBoundedWorker;
        this.maxUnboundedWorker = config.maxUnboundedWorker;
        this.channelDrainTimeoutMillis = config.channelDrainTimeoutMillis;
        this.customHandleDrainTimeoutMillis = config.customHandleDrainTimeoutMillis;
        this.bufferRingConfigs = config.bufferRingConfigs == null ? null : new HashSet<>(config.bufferRingConfigs);
        this.singleIssuer = config.singleIssuer;
        this.eventFdPollMultishot = config.eventFdPollMultishot;
        this.minWaitTimeoutMicros = config.minWaitTimeoutMicros;
        this.minWaitBatchSize = config.minWaitBatchSize;
    }
    /**
     * Return the ring size of the io_uring instance.
     * @return the ring size of the io_uring instance.
     */
    public int getRingSize() {
        return ringSize;
    }

    /**
     * Return the size of the io_uring cqe.
     * @return the cq size of the io_uring.
     */
    public int getCqSize() {
        return cqSize;
    }

    /**
     * Return the maximum number of bounded iowq worker threads.
     * @return the maximum number of bounded iowq worker threads.
     */
    public int getMaxBoundedWorker() {
        return maxBoundedWorker;
    }

    /**
     * Return the maximum number of unbounded iowq worker threads.
     * @return the maximum number of unbounded iowq worker threads.
     */
    public int getMaxUnboundedWorker() {
        return maxUnboundedWorker;
    }

    /**
     * Returns the shutdown timeout for Netty channel I/O in milliseconds (default 1000),
     * or {@code -1} to wait indefinitely.
     */
    public int getChannelDrainTimeoutMillis() {
        return channelDrainTimeoutMillis;
    }

    /**
     * Returns the shutdown timeout for custom {@link IoUringIoHandle} I/O in milliseconds (default 1000),
     * or {@code -1} to wait indefinitely.
     */
    public int getCustomHandleDrainTimeoutMillis() {
        return customHandleDrainTimeoutMillis;
    }

    /**
     * Sets the maximum time to wait for Netty channel I/O during shutdown (default 1000 ms).
     * All channels share this timeout across calls to {@link IoUringIoHandler#prepareToDestroy()}
     * and {@link IoUringIoHandler#destroy()}.
     * <p>
     * If the timeout expires, file descriptors and buffers may leak. Waiting indefinitely can prevent
     * the event loop from terminating if an operation never completes.
     *
     * @param timeoutMillis the timeout in milliseconds, {@code 0} to skip waiting, or {@code -1} to wait indefinitely
     * @return this configuration
     * @throws IllegalArgumentException if {@code timeoutMillis} is less than {@code -1}
     * @see #setCustomHandleDrainTimeoutMillis(int)
     */
    public IoUringIoHandlerConfig setChannelDrainTimeoutMillis(int timeoutMillis) {
        channelDrainTimeoutMillis = ObjectUtil.checkInRange(timeoutMillis, -1, Integer.MAX_VALUE, "timeoutMillis");
        return this;
    }

    /**
     * Sets the maximum time to wait for custom {@link IoUringIoHandle} I/O during shutdown (default 1000 ms).
     * All custom handles share this timeout, which starts after the channel drain phase.
     * <p>
     * If the timeout expires, file descriptors and buffers may leak. Waiting indefinitely can prevent
     * the event loop from terminating if a handle leaves an operation such as a poll pending.
     *
     * @param timeoutMillis the timeout in milliseconds, {@code 0} to skip waiting, or {@code -1} to wait indefinitely
     * @return this configuration
     * @throws IllegalArgumentException if {@code timeoutMillis} is less than {@code -1}
     * @see #setChannelDrainTimeoutMillis(int)
     */
    public IoUringIoHandlerConfig setCustomHandleDrainTimeoutMillis(int timeoutMillis) {
        customHandleDrainTimeoutMillis = ObjectUtil.checkInRange(timeoutMillis, -1, Integer.MAX_VALUE, "timeoutMillis");
        return this;
    }

    /**
     * Set the ring size of the io_uring instance.
     * @param ringSize the ring size of the io_uring instance.
     * @return reference to this, so the API can be used fluently
     */
    public IoUringIoHandlerConfig setRingSize(int ringSize) {
        this.ringSize = ObjectUtil.checkPositive(ringSize, "ringSize");
        return this;
    }

    /**
     * Set the size of the io_uring cqe.
     * @param cqSize the size of the io_uring cqe.
     * @throws IllegalArgumentException if cqSize is less than ringSize, or not a power of 2
     * @return reference to this, so the API can be used fluently
     */
    public IoUringIoHandlerConfig setCqSize(int cqSize) {
        ObjectUtil.checkPositive(cqSize, "cqSize");
        this.cqSize = checkCqSize(cqSize);
        return this;
    }

    private int checkCqSize(int cqSize) {
        if (cqSize < ringSize) {
            throw new IllegalArgumentException("cqSize must be greater than or equal to ringSize");
        }

        boolean isPowerOfTwo = Integer.bitCount(cqSize) == 1;
        if (!isPowerOfTwo) {
            throw new IllegalArgumentException("cqSize: " + cqSize + " (expected: power of 2)");
        }
        return cqSize;
    }

    /**
     * Set the maximum number of bounded iowq worker threads.
     * @param maxBoundedWorker the maximum number of bounded iowq worker threads,
     *                         or 0 for the Linux kernel default
     * @return reference to this, so the API can be used fluently
     */
    public IoUringIoHandlerConfig setMaxBoundedWorker(int maxBoundedWorker) {
        this.maxBoundedWorker = ObjectUtil.checkPositiveOrZero(maxBoundedWorker, "maxBoundedWorker");
        return this;
    }

    /**
     * Set the maximum number of unbounded iowq worker threads.
     * @param maxUnboundedWorker the maximum number of unbounded iowq worker threads,
     *                           of 0 for the Linux kernel default
     * @return reference to this, so the API can be used fluently
     */
    public IoUringIoHandlerConfig setMaxUnboundedWorker(int maxUnboundedWorker) {
        this.maxUnboundedWorker = ObjectUtil.checkPositiveOrZero(maxUnboundedWorker, "maxUnboundedWorker");
        return this;
    }

    /**
     * Add a buffer ring configuration to the list of buffer ring configurations.
     * Each {@link IoUringBufferRingConfig} must have a different {@link IoUringBufferRingConfig#bufferGroupId()}.
     *
     * @param ringConfig        the buffer ring configuration to append.
     * @return reference to this, so the API can be used fluently
     */
    public IoUringIoHandlerConfig setBufferRingConfig(IoUringBufferRingConfig... ringConfig) {
        Set<IoUringBufferRingConfig> configSet = new HashSet<>(ringConfig.length);
        for (IoUringBufferRingConfig bufferRingConfig : ringConfig) {
            if (!configSet.add(bufferRingConfig)) {
                throw new IllegalArgumentException("Duplicated buffer group id: " + bufferRingConfig.bufferGroupId());
            }
        }
        bufferRingConfigs = configSet;
        return this;
    }

    /**
     * Set if {@code IORING_SETUP_SINGLE_ISSUER} should be used when setup the ring. This is {@code true} by default
     * for performance reasons but also means that the {@link Thread} that is used to drive the
     * {@link io.netty.channel.IoHandler} can never change. If you want the flexibility to change the {@link Thread},
     * to for example make use of the {@link io.netty.util.concurrent.AutoScalingEventExecutorChooserFactory} it's
     * possible to not use {@code IORING_SETUP_SINGLE_ISSUER}. This will trade scalibility / flexibility
     * and performance.
     *
     * @param singleIssuer  {@code true} if {@code IORING_SETUP_SINGLE_ISSUER} should be used, {@code false} otherwise
     * @return reference to this, so the API can be used fluently
     */
    public IoUringIoHandlerConfig setSingleIssuer(boolean singleIssuer) {
        this.singleIssuer = singleIssuer;
        return this;
    }

    /**
     * Wait for a batch of completions for a minimum time when the event loop blocks, instead of waking up for the first
     * completion. This uses {@code min_wait_usec} of {@code io_uring_enter(2)}, which needs Linux 6.12 or later, see
     * {@link IoUring#isMinWaitTimeoutSupported()}.
     * <p>
     * When the event loop blocks, it waits up to {@code minWaitTimeout} for {@code batchSize} completions. Once
     * {@code minWaitTimeout} expired, it wakes up as soon as there is at least one completion. This means fewer wakeups
     * and bigger batches of completions to process, but it may also delay the processing of a completion by up to
     * {@code minWaitTimeout}. This does not apply to waking up the event loop, for example for tasks that are
     * submitted from other threads, or for scheduled tasks that need to run before {@code minWaitTimeout} expired: the
     * event loop still wakes up for them right away. Each such wakeup needs one more submission and completion. If the
     * event loop already knows that it needs to wake up before {@code minWaitTimeout} expired, for example to run a
     * scheduled task that is due, it does not wait for a batch at all.
     * <p>
     * This needs {@link #setSingleIssuer(boolean) setSingleIssuer(true)}, which is the default: up to Linux 7.0 the
     * kernel may not wake up for a single completion after {@code minWaitTimeout} expired otherwise.
     * <p>
     * This also needs a {@link #setRingSize(int) ring size} of at least {@code 2}.
     * <p>
     * This is disabled by default, and a {@code minWaitTimeout} of {@code 0} disables it again.
     *
     * @param minWaitTimeout    the minimum time to wait for {@code batchSize} completions, or {@code 0} to disable.
     *                          Must be at least one microsecond, and at most {@link Integer#MAX_VALUE} microseconds.
     * @param unit              the unit of {@code minWaitTimeout}.
     * @param batchSize         the number of completions to wait for. Must be at least {@code 2} if
     *                          {@code minWaitTimeout} is not {@code 0}.
     * @return reference to this, so the API can be used fluently
     */
    public IoUringIoHandlerConfig setMinWaitTimeout(long minWaitTimeout, TimeUnit unit, int batchSize) {
        ObjectUtil.checkPositiveOrZero(minWaitTimeout, "minWaitTimeout");
        ObjectUtil.checkNotNull(unit, "unit");
        if (minWaitTimeout == 0) {
            this.minWaitTimeoutMicros = 0;
            this.minWaitBatchSize = 1;
            return this;
        }
        long micros = unit.toMicros(minWaitTimeout);
        if (micros < 1 || micros > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("minWaitTimeout: " + minWaitTimeout + ' ' + unit +
                    " (expected: between 1 and " + Integer.MAX_VALUE + " microseconds)");
        }
        if (batchSize < 2) {
            throw new IllegalArgumentException("batchSize: " + batchSize + " (expected: >= 2)");
        }
        this.minWaitTimeoutMicros = (int) micros;
        this.minWaitBatchSize = batchSize;
        return this;
    }

    /**
     * Returns the minimum time to wait for a batch of completions, see
     * {@link #setMinWaitTimeout(long, TimeUnit, int)}. {@code 0} means disabled.
     *
     * @param unit  the unit of the returned value.
     * @return      the minimum time to wait for a batch of completions.
     */
    public long getMinWaitTimeout(TimeUnit unit) {
        return unit.convert(minWaitTimeoutMicros, TimeUnit.MICROSECONDS);
    }

    /**
     * Returns the number of completions to wait for during the minimum wait time, see
     * {@link #setMinWaitTimeout(long, TimeUnit, int)}. {@code 1} if the minimum wait time is disabled.
     *
     * @return  the number of completions to wait for.
     */
    public int getMinWaitBatchSize() {
        return minWaitBatchSize;
    }

    /**
     * Get the list of buffer ring configurations.
     * @return the copy of buffer ring configurations.
     */
    public List<IoUringBufferRingConfig> getBufferRingConfigs() {
        return bufferRingConfigs == null ? Collections.emptyList() : new ArrayList<>(bufferRingConfigs);
    }

    boolean needRegisterIowqMaxWorker() {
        return maxBoundedWorker > 0 || maxUnboundedWorker > 0;
    }

    boolean needSetupCqeSize() {
        return cqSize != IoUring.DISABLE_SETUP_CQ_SIZE;
    }

    Set<IoUringBufferRingConfig> getInternBufferRingConfigs() {
        return bufferRingConfigs;
    }

    boolean singleIssuer() {
        return singleIssuer;
    }

    int minWaitTimeoutMicros() {
        return minWaitTimeoutMicros;
    }

    // Visible for testing, so we can test the eventfd based wakeup with single and multishot polls.
    IoUringIoHandlerConfig setEventFdPollMultishot(boolean eventFdPollMultishot) {
        this.eventFdPollMultishot = eventFdPollMultishot;
        return this;
    }

    boolean eventFdPollMultishot() {
        return eventFdPollMultishot;
    }

    IoUringIoHandlerConfig verifyAndClone() {
        // Ensure that we load all native bits as otherwise it may fail when try to use native methods in IovArray
        IoUring.ensureAvailability();

        if (needSetupCqeSize()) {
            if (!IoUring.isSetupCqeSizeSupported()) {
                throw new UnsupportedOperationException("IORING_SETUP_CQSIZE is not supported");
            }
            checkCqSize(getCqSize());
        }

        if (minWaitTimeoutMicros > 0) {
            if (!IoUring.isMinWaitTimeoutSupported()) {
                throw new UnsupportedOperationException("IORING_FEAT_MIN_TIMEOUT is not supported");
            }
            // Without IORING_SETUP_DEFER_TASKRUN, the kernel only wakes us once batchSize completions are there, even
            // after the minimum wait time expired. This was fixed by kernel commit 29fe1bd01b99 in Linux 7.1. We can't
            // tell if a kernel has the fix, so only allow it if we use IORING_SETUP_DEFER_TASKRUN, which needs
            // IORING_SETUP_SINGLE_ISSUER.
            if (!singleIssuer) {
                throw new UnsupportedOperationException("setMinWaitTimeout(...) needs setSingleIssuer(true)");
            }
            if (!IoUring.isSetupDeferTaskrunSupported()) {
                throw new UnsupportedOperationException(
                        "setMinWaitTimeout(...) needs IORING_SETUP_DEFER_TASKRUN, which is not supported");
            }
            // We need to submit the eventfd read and the linked IORING_OP_TIMEOUT together.
            if (getRingSize() < 2) {
                throw new IllegalArgumentException(
                        "ringSize: " + getRingSize() + " (expected: >= 2 if setMinWaitTimeout(...) is used)");
            }
        }

        if (eventFdPollMultishot && !IoUring.isPollAddMultishotSupported()) {
            throw new UnsupportedOperationException("IORING_POLL_ADD_MULTI is not supported");
        }

        Set<IoUringBufferRingConfig> bufferRingConfigs = getInternBufferRingConfigs();
        if (bufferRingConfigs != null && !bufferRingConfigs.isEmpty() && !IoUring.isRegisterBufferRingSupported()) {
            throw new UnsupportedOperationException("IORING_REGISTER_PBUF_RING is not supported");
        }

        return new IoUringIoHandlerConfig(this);
    }
}
