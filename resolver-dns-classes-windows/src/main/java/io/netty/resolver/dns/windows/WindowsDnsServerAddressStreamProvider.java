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
package io.netty.resolver.dns.windows;

import io.netty.resolver.dns.DefaultDnsServerAddressStreamProvider;
import io.netty.resolver.dns.DnsServerAddressStream;
import io.netty.resolver.dns.DnsServerAddressStreamProvider;
import io.netty.resolver.dns.DnsServerAddresses;
import io.netty.util.internal.ClassInitializerUtil;
import io.netty.util.internal.NativeLibraryLoader;
import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.ThrowableUtil;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link DnsServerAddressStreamProvider} implementation which uses
 * <a href="https://learn.microsoft.com/en-us/windows/win32/api/iphlpapi/nf-iphlpapi-getadaptersaddresses">
 * GetAdaptersAddresses</a> to retrieve the name servers that are currently configured on Windows.
 */
public final class WindowsDnsServerAddressStreamProvider implements DnsServerAddressStreamProvider {

    private static final InternalLogger logger =
            InternalLoggerFactory.getInstance(WindowsDnsServerAddressStreamProvider.class);

    private static final Throwable UNAVAILABILITY_CAUSE;

    // Let's refresh every 10 seconds, the same as we do on macOS.
    private static final long REFRESH_INTERVAL = TimeUnit.SECONDS.toNanos(10);

    static {
        // Preload all classes that will be used in the OnLoad(...) function of JNI to eliminate the possibility of a
        // class-loader deadlock. This is a workaround for https://github.com/netty/netty/issues/11209.

        // This needs to match all the classes that are loaded via NETTY_JNI_UTIL_LOAD_CLASS or looked up via
        // NETTY_JNI_UTIL_FIND_CLASS.
        ClassInitializerUtil.tryLoadClasses(WindowsDnsServerAddressStreamProvider.class,
                // netty_resolver_dns_windows
                NetworkAdapter.class, byte[].class, String.class
        );

        Throwable cause = null;
        try {
            loadNativeLibrary();
        } catch (Throwable error) {
            cause = error;
        }
        UNAVAILABILITY_CAUSE = cause;
    }

    private static void loadNativeLibrary() {
        if (!PlatformDependent.isWindows()) {
            throw new IllegalStateException("Only supported on Windows");
        }
        String staticLibName = "netty_resolver_dns_native_windows";
        String sharedLibName = staticLibName + '_' + PlatformDependent.normalizedArch();
        ClassLoader cl = PlatformDependent.getClassLoader(WindowsDnsServerAddressStreamProvider.class);
        try {
            NativeLibraryLoader.load(sharedLibName, cl);
        } catch (UnsatisfiedLinkError e1) {
            try {
                NativeLibraryLoader.load(staticLibName, cl);
                logger.debug("Failed to load {}", sharedLibName, e1);
            } catch (UnsatisfiedLinkError e2) {
                ThrowableUtil.addSuppressed(e1, e2);
                throw e1;
            }
        }
    }

    /**
     * Returns {@code true} if the native library could be loaded and this provider can be used.
     */
    public static boolean isAvailable() {
        return UNAVAILABILITY_CAUSE == null;
    }

    /**
     * Ensure that the native library could be loaded, throws an {@link UnsatisfiedLinkError} otherwise.
     */
    public static void ensureAvailability() {
        if (UNAVAILABILITY_CAUSE != null) {
            throw (Error) new UnsatisfiedLinkError(
                    "failed to load the required native library").initCause(UNAVAILABILITY_CAUSE);
        }
    }

    /**
     * Returns the cause of unavailability, or {@code null} if this provider is available.
     */
    public static Throwable unavailabilityCause() {
        return UNAVAILABILITY_CAUSE;
    }

    /**
     * Returns the DNS search domains that are currently configured on the system.
     * <p>
     * If a global suffix search list is configured only that list is returned. Otherwise the list consists of
     * the primary DNS suffix of the computer followed by the connection specific suffixes of the network adapters.
     */
    public static List<String> searchDomains() {
        ensureAvailability();
        return WindowsDnsConfiguration.searchDomains(globalSearchList(), primaryDnsSuffix(), adapters());
    }

    private volatile DnsServerAddresses currentNameServers;
    private final AtomicLong lastRefresh;

    public WindowsDnsServerAddressStreamProvider() {
        ensureAvailability();
        currentNameServers = retrieveCurrentNameServers();
        lastRefresh = new AtomicLong(System.nanoTime());
    }

    private static DnsServerAddresses retrieveCurrentNameServers() {
        List<InetSocketAddress> nameServers = WindowsDnsConfiguration.nameServers(adapters());
        if (nameServers.isEmpty()) {
            return null;
        }
        return DnsServerAddresses.sequential(nameServers);
    }

    @Override
    public DnsServerAddressStream nameServerAddressStream(String hostname) {
        long last = lastRefresh.get();
        DnsServerAddresses nameServers = currentNameServers;
        if (System.nanoTime() - last > REFRESH_INTERVAL) {
            // This is slightly racy which means it will be possible still use the old configuration for a small
            // amount of time, but that's ok.
            if (lastRefresh.compareAndSet(last, System.nanoTime())) {
                try {
                    nameServers = currentNameServers = retrieveCurrentNameServers();
                } catch (RuntimeException e) {
                    // Keep using the old configuration and try again at the next refresh.
                    logger.debug("Failed to refresh the name servers, using the previous configuration", e);
                }
            }
        }
        if (nameServers == null) {
            // No name servers are configured, which happens for example when there is no network connection.
            return DefaultDnsServerAddressStreamProvider.INSTANCE.nameServerAddressStream(hostname);
        }
        return nameServers.stream();
    }

    private static native NetworkAdapter[] adapters();

    private static native String primaryDnsSuffix();

    private static native String globalSearchList();
}
