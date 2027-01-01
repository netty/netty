/*
 * Copyright 2017 The Netty Project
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
package io.netty.resolver.dns;

import io.netty.util.internal.PlatformDependent;
import io.netty.util.internal.logging.InternalLogger;
import io.netty.util.internal.logging.InternalLoggerFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.security.AccessController;
import java.security.PrivilegedAction;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Utility methods related to {@link DnsServerAddressStreamProvider}.
 */
public final class DnsServerAddressStreamProviders {

    private static final InternalLogger LOGGER =
            InternalLoggerFactory.getInstance(DnsServerAddressStreamProviders.class);
    private static final Constructor<? extends DnsServerAddressStreamProvider> STREAM_PROVIDER_CONSTRUCTOR;
    private static final Method SEARCH_DOMAINS_METHOD;
    private static final String MACOS_PROVIDER_CLASS_NAME =
            "io.netty.resolver.dns.macos.MacOSDnsServerAddressStreamProvider";
    private static final String WINDOWS_PROVIDER_CLASS_NAME =
            "io.netty.resolver.dns.windows.WindowsDnsServerAddressStreamProvider";

    static {
        Constructor<? extends DnsServerAddressStreamProvider> constructor = null;
        Method searchDomainsMethod = null;
        final String providerClassName;
        final String osName;
        final String artifactId;
        if (PlatformDependent.isOsx()) {
            providerClassName = MACOS_PROVIDER_CLASS_NAME;
            osName = "MacOS";
            artifactId = "netty-resolver-dns-native-macos";
        } else if (PlatformDependent.isWindows()) {
            providerClassName = WINDOWS_PROVIDER_CLASS_NAME;
            osName = "Windows";
            artifactId = "netty-resolver-dns-native-windows";
        } else {
            providerClassName = null;
            osName = null;
            artifactId = null;
        }
        if (providerClassName != null) {
            try {
                // As the provider is contained in another jar which depends on this jar
                // we use reflection to use it if its on the classpath.
                Object maybeProvider = AccessController.doPrivileged(new PrivilegedAction<Object>() {
                    @Override
                    public Object run() {
                        try {
                            return Class.forName(
                                    providerClassName,
                                    true,
                                    DnsServerAddressStreamProviders.class.getClassLoader());
                        } catch (Throwable cause) {
                            return cause;
                        }
                    }
                });
                if (maybeProvider instanceof Class) {
                    @SuppressWarnings("unchecked")
                    Class<? extends DnsServerAddressStreamProvider> providerClass =
                            (Class<? extends DnsServerAddressStreamProvider>) maybeProvider;
                    constructor = providerClass.getConstructor();
                    constructor.newInstance();  // ctor ensures availability
                    if (PlatformDependent.isWindows()) {
                        // On Windows there is no resolv.conf, so the provider also supplies the search domains.
                        searchDomainsMethod = providerClass.getMethod("searchDomains");
                    }
                    LOGGER.debug("{}: available", providerClassName);
                } else {
                    throw (Throwable) maybeProvider;
                }
            } catch (ClassNotFoundException cause) {
                LOGGER.warn("Can not find {} in the classpath, fallback to system defaults. This may result in "
                        + "incorrect DNS resolutions on {}. Check whether you have a dependency on "
                        + "'io.netty:{}'", providerClassName, osName, artifactId);
            } catch (Throwable cause) {
                if (LOGGER.isDebugEnabled()) {
                    LOGGER.error("Unable to load {}, fallback to system defaults. This may result in "
                            + "incorrect DNS resolutions on {}. Check whether you have a dependency on "
                            + "'io.netty:{}'", providerClassName, osName, artifactId, cause);
                } else {
                    LOGGER.error("Unable to load {}, fallback to system defaults. This may result in "
                            + "incorrect DNS resolutions on {}. Check whether you have a dependency on "
                            + "'io.netty:{}'. Use DEBUG level to see the full stack: {}",
                            providerClassName, osName, artifactId,
                            cause.getCause() != null ? cause.getCause().toString() : cause.toString());
                }
                constructor = null;
                searchDomainsMethod = null;
            }
        }
        STREAM_PROVIDER_CONSTRUCTOR = constructor;
        SEARCH_DOMAINS_METHOD = searchDomainsMethod;
    }

    private DnsServerAddressStreamProviders() {
    }

    /**
     * A {@link DnsServerAddressStreamProvider} which inherits the DNS servers from your local host's configuration.
     * <p>
     * Note that only macOS, Linux and Windows are currently supported. On macOS this requires a dependency on
     * {@code io.netty:netty-resolver-dns-native-macos}, on Windows a dependency on
     * {@code io.netty:netty-resolver-dns-native-windows}.
     * @return A {@link DnsServerAddressStreamProvider} which inherits the DNS servers from your local host's
     * configuration.
     */
    public static DnsServerAddressStreamProvider platformDefault() {
        if (STREAM_PROVIDER_CONSTRUCTOR != null) {
            try {
                return STREAM_PROVIDER_CONSTRUCTOR.newInstance();
            } catch (IllegalAccessException | InstantiationException | InvocationTargetException e) {
                // ignore
            }
        }
        return unixDefault();
    }

    /**
     * Returns the search domains of the platform specific provider, or {@code null} if there is no such provider or
     * it doesn't supply search domains. This is currently only the case on Windows.
     */
    @SuppressWarnings("unchecked")
    static List<String> platformSearchDomains() throws Exception {
        if (SEARCH_DOMAINS_METHOD == null) {
            return null;
        }
        try {
            return (List<String>) SEARCH_DOMAINS_METHOD.invoke(null);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        }
    }

    public static DnsServerAddressStreamProvider unixDefault() {
        return DefaultProviderHolder.DEFAULT_DNS_SERVER_ADDRESS_STREAM_PROVIDER;
    }

    // We use a Holder class to only initialize DEFAULT_DNS_SERVER_ADDRESS_STREAM_PROVIDER if we really
    // need it.
    private static final class DefaultProviderHolder {
        // We use 5 minutes which is the same as what OpenJDK is using in sun.net.dns.ResolverConfigurationImpl.
        private static final long REFRESH_INTERVAL = TimeUnit.MINUTES.toNanos(5);

        // On Windows this is only used if netty-resolver-dns-native-windows is not available, see platformDefault().
        static final DnsServerAddressStreamProvider DEFAULT_DNS_SERVER_ADDRESS_STREAM_PROVIDER =
                new DnsServerAddressStreamProvider() {
                    private volatile DnsServerAddressStreamProvider currentProvider = provider();
                    private final AtomicLong lastRefresh = new AtomicLong(System.nanoTime());

                    @Override
                    public DnsServerAddressStream nameServerAddressStream(String hostname) {
                        long last = lastRefresh.get();
                        DnsServerAddressStreamProvider current = currentProvider;
                        if (System.nanoTime() - last > REFRESH_INTERVAL) {
                            // This is slightly racy which means it will be possible still use the old configuration
                            // for a small amount of time, but that's ok.
                            if (lastRefresh.compareAndSet(last, System.nanoTime())) {
                                current = currentProvider = provider();
                            }
                        }
                        return current.nameServerAddressStream(hostname);
                    }

                    private DnsServerAddressStreamProvider provider() {
                        // If on windows just use the DefaultDnsServerAddressStreamProvider.INSTANCE as otherwise
                        // we will log some error which may be confusing.
                        return PlatformDependent.isWindows() ? DefaultDnsServerAddressStreamProvider.INSTANCE :
                                UnixResolverDnsServerAddressStreamProvider.parseSilently();
                    }
                };
    }
}
