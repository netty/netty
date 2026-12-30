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
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif

// winsock2.h must be included before windows.h
#include <winsock2.h>
#include <ws2tcpip.h>
#include <windows.h>
#include <iphlpapi.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <wchar.h>
#include <jni.h>

// Add define if NETTY_BUILD_STATIC is defined so it is picked up in netty_jni_util.c
#ifdef NETTY_BUILD_STATIC
#define NETTY_JNI_UTIL_BUILD_STATIC
#endif

#include "netty_jni_util.h"

#define PROVIDER_CLASSNAME "io/netty/resolver/dns/windows/WindowsDnsServerAddressStreamProvider"
#define NETWORK_ADAPTER_CLASSNAME "io/netty/resolver/dns/windows/NetworkAdapter"

// GetAdaptersAddresses and RegGetValueW may need a few tries if the configuration changes between the calls.
#define MAX_TRIES 3
// Recommended initial size, see
// https://learn.microsoft.com/en-us/windows/win32/api/iphlpapi/nf-iphlpapi-getadaptersaddresses
#define INITIAL_ADAPTERS_BUFFER_SIZE 15000
// A DNS name is at most 255 characters.
#define MAX_DNS_NAME_LENGTH 255
// Upper bound for the global search list we read from the registry.
#define MAX_SEARCH_LIST_BYTES (64 * 1024)

#define IPV4_ADDRESS_LENGTH 4
#define IPV6_ADDRESS_LENGTH 16
#define IPV6_ADDRESS_WITH_SCOPE_LENGTH (IPV6_ADDRESS_LENGTH + 4)

static jweak networkAdapterClassWeak = NULL;
static jclass byteArrayClass = NULL;
static jclass stringClass = NULL;
static jmethodID networkAdapterCtorId = NULL;
static char const* staticPackagePrefix = NULL;

static void throwException(JNIEnv* env, const char* className, const char* message) {
    jclass exceptionClass = (*env)->FindClass(env, className);
    if (exceptionClass == NULL) {
        // An exception (most likely NoClassDefFoundError) is already pending.
        return;
    }
    (*env)->ThrowNew(env, exceptionClass, message);
    (*env)->DeleteLocalRef(env, exceptionClass);
}

static void throwIllegalStateException(JNIEnv* env, const char* message, unsigned long errorCode) {
    char buffer[128];
    snprintf(buffer, sizeof(buffer), "%s (error code: %lu)", message, errorCode);
    throwException(env, "java/lang/IllegalStateException", buffer);
}

static void throwOutOfMemoryError(JNIEnv* env) {
    throwException(env, "java/lang/OutOfMemoryError", "Unable to allocate memory");
}

// Returns NULL and throws an exception on failure. The caller must free() the returned value.
static IP_ADAPTER_ADDRESSES* readAdapterAddresses(JNIEnv* env) {
    // We only need the DNS servers and suffixes.
    const ULONG flags = GAA_FLAG_SKIP_UNICAST | GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST |
            GAA_FLAG_SKIP_FRIENDLY_NAME;
    ULONG bufferSize = INITIAL_ADAPTERS_BUFFER_SIZE;
    ULONG result = ERROR_BUFFER_OVERFLOW;

    for (int tries = 0; tries < MAX_TRIES && result == ERROR_BUFFER_OVERFLOW; tries++) {
        IP_ADAPTER_ADDRESSES* addresses = (IP_ADAPTER_ADDRESSES*) malloc(bufferSize);
        if (addresses == NULL) {
            throwOutOfMemoryError(env);
            return NULL;
        }
        // On ERROR_BUFFER_OVERFLOW bufferSize is updated to the required size.
        result = GetAdaptersAddresses(AF_UNSPEC, flags, NULL, addresses, &bufferSize);
        if (result == NO_ERROR) {
            return addresses;
        }
        free(addresses);
        if (result == ERROR_NO_DATA) {
            // No adapters at all.
            return NULL;
        }
    }
    throwIllegalStateException(env, "GetAdaptersAddresses failed", result);
    return NULL;
}

static int isRelevantAdapter(const IP_ADAPTER_ADDRESSES* adapter) {
    return adapter->OperStatus == IfOperStatusUp && adapter->IfType != IF_TYPE_SOFTWARE_LOOPBACK;
}

static jstring wideToString(JNIEnv* env, const WCHAR* str, size_t maxLength) {
    // WCHAR is UTF-16 on Windows, which is what Java uses as well.
    size_t length = wcsnlen(str, maxLength);
    return (*env)->NewString(env, (const jchar*) str, (jsize) length);
}

// Encodes the address in the format that WindowsDnsConfiguration.toInetAddress(...) expects.
// Returns NULL without a pending exception if the address family is not supported.
static jbyteArray socketAddressToBytes(JNIEnv* env, const SOCKET_ADDRESS* socketAddress) {
    const SOCKADDR* sockaddr = socketAddress->lpSockaddr;
    if (sockaddr == NULL) {
        return NULL;
    }
    if (sockaddr->sa_family == AF_INET && socketAddress->iSockaddrLength >= (INT) sizeof(SOCKADDR_IN)) {
        const SOCKADDR_IN* in = (const SOCKADDR_IN*) sockaddr;
        jbyteArray bytes = (*env)->NewByteArray(env, IPV4_ADDRESS_LENGTH);
        if (bytes != NULL) {
            (*env)->SetByteArrayRegion(env, bytes, 0, IPV4_ADDRESS_LENGTH, (const jbyte*) &in->sin_addr);
        }
        return bytes;
    }
    if (sockaddr->sa_family == AF_INET6 && socketAddress->iSockaddrLength >= (INT) sizeof(SOCKADDR_IN6)) {
        const SOCKADDR_IN6* in6 = (const SOCKADDR_IN6*) sockaddr;
        jbyte buffer[IPV6_ADDRESS_WITH_SCOPE_LENGTH];
        ULONG scopeId = in6->sin6_scope_id;
        memcpy(buffer, &in6->sin6_addr, IPV6_ADDRESS_LENGTH);
        buffer[16] = (jbyte) (scopeId >> 24);
        buffer[17] = (jbyte) (scopeId >> 16);
        buffer[18] = (jbyte) (scopeId >> 8);
        buffer[19] = (jbyte) scopeId;
        jbyteArray bytes = (*env)->NewByteArray(env, IPV6_ADDRESS_WITH_SCOPE_LENGTH);
        if (bytes != NULL) {
            (*env)->SetByteArrayRegion(env, bytes, 0, IPV6_ADDRESS_WITH_SCOPE_LENGTH, buffer);
        }
        return bytes;
    }
    return NULL;
}

// Returns NULL with a pending exception on failure.
static jobjectArray nameServersToJava(JNIEnv* env, const IP_ADAPTER_ADDRESSES* adapter) {
    jsize count = 0;
    for (const IP_ADAPTER_DNS_SERVER_ADDRESS* server = adapter->FirstDnsServerAddress; server != NULL;
            server = server->Next) {
        count++;
    }
    jobjectArray array = (*env)->NewObjectArray(env, count, byteArrayClass, NULL);
    if (array == NULL) {
        return NULL;
    }
    jsize index = 0;
    for (const IP_ADAPTER_DNS_SERVER_ADDRESS* server = adapter->FirstDnsServerAddress;
            server != NULL && index < count; server = server->Next, index++) {
        jbyteArray bytes = socketAddressToBytes(env, &server->Address);
        if (bytes == NULL) {
            if ((*env)->ExceptionCheck(env)) {
                return NULL;
            }
            // Unsupported address family, leave the entry null.
            continue;
        }
        (*env)->SetObjectArrayElement(env, array, index, bytes);
        (*env)->DeleteLocalRef(env, bytes);
    }
    return array;
}

// Returns NULL with a pending exception on failure.
static jobjectArray searchSuffixesToJava(JNIEnv* env, const IP_ADAPTER_ADDRESSES* adapter) {
    jsize count = 0;
    for (const IP_ADAPTER_DNS_SUFFIX* suffix = adapter->FirstDnsSuffix; suffix != NULL; suffix = suffix->Next) {
        count++;
    }
    jobjectArray array = (*env)->NewObjectArray(env, count, stringClass, NULL);
    if (array == NULL) {
        return NULL;
    }
    jsize index = 0;
    for (const IP_ADAPTER_DNS_SUFFIX* suffix = adapter->FirstDnsSuffix; suffix != NULL && index < count;
            suffix = suffix->Next, index++) {
        // String is a fixed size array, don't read past it even if it is not terminated.
        jstring str = wideToString(env, suffix->String, MAX_DNS_SUFFIX_STRING_LENGTH);
        if (str == NULL) {
            return NULL;
        }
        (*env)->SetObjectArrayElement(env, array, index, str);
        (*env)->DeleteLocalRef(env, str);
    }
    return array;
}

// Returns NULL with a pending exception on failure.
static jobject adapterToJava(JNIEnv* env, jclass networkAdapterClass, const IP_ADAPTER_ADDRESSES* adapter) {
    // We create a few local references per adapter, use a frame so they are released once we are done.
    if ((*env)->PushLocalFrame(env, 8) != 0) {
        return NULL;
    }
    jobject result = NULL;
    jstring dnsSuffix = NULL;

    jobjectArray nameServers = nameServersToJava(env, adapter);
    if (nameServers == NULL) {
        goto done;
    }
    jobjectArray searchSuffixes = searchSuffixesToJava(env, adapter);
    if (searchSuffixes == NULL) {
        goto done;
    }
    if (adapter->DnsSuffix != NULL) {
        dnsSuffix = wideToString(env, adapter->DnsSuffix, MAX_DNS_NAME_LENGTH);
        if (dnsSuffix == NULL) {
            goto done;
        }
    }
    result = (*env)->NewObject(env, networkAdapterClass, networkAdapterCtorId, nameServers, dnsSuffix,
            searchSuffixes, (jint) adapter->Ipv4Metric, (jint) adapter->Ipv6Metric);
done:
    return (*env)->PopLocalFrame(env, result);
}

// JNI Registered Methods Begin

static jobjectArray netty_resolver_dns_windows_adapters(JNIEnv* env, jclass clazz) {
    jclass networkAdapterClass = NULL;
    jobjectArray array = NULL;
    IP_ADAPTER_ADDRESSES* addresses = readAdapterAddresses(env);
    if (addresses == NULL && (*env)->ExceptionCheck(env)) {
        return NULL;
    }

    NETTY_JNI_UTIL_NEW_LOCAL_FROM_WEAK(env, networkAdapterClass, networkAdapterClassWeak, error);

    jsize count = 0;
    for (const IP_ADAPTER_ADDRESSES* adapter = addresses; adapter != NULL; adapter = adapter->Next) {
        if (isRelevantAdapter(adapter)) {
            count++;
        }
    }

    array = (*env)->NewObjectArray(env, count, networkAdapterClass, NULL);
    if (array == NULL) {
        goto error;
    }

    jsize index = 0;
    for (const IP_ADAPTER_ADDRESSES* adapter = addresses; adapter != NULL && index < count; adapter = adapter->Next) {
        if (!isRelevantAdapter(adapter)) {
            continue;
        }
        jobject javaAdapter = adapterToJava(env, networkAdapterClass, adapter);
        if (javaAdapter == NULL) {
            goto error;
        }
        (*env)->SetObjectArrayElement(env, array, index++, javaAdapter);
        (*env)->DeleteLocalRef(env, javaAdapter);
    }

    free(addresses);
    NETTY_JNI_UTIL_DELETE_LOCAL(env, networkAdapterClass);
    return array;
error:
    free(addresses);
    NETTY_JNI_UTIL_DELETE_LOCAL(env, networkAdapterClass);
    NETTY_JNI_UTIL_DELETE_LOCAL(env, array);
    return NULL;
}

static jstring netty_resolver_dns_windows_primaryDnsSuffix(JNIEnv* env, jclass clazz) {
    WCHAR buffer[MAX_DNS_NAME_LENGTH + 1];
    DWORD size = MAX_DNS_NAME_LENGTH + 1;
    // On success size contains the number of characters, excluding the terminating null character.
    if (!GetComputerNameExW(ComputerNameDnsDomain, buffer, &size) || size == 0 || size > MAX_DNS_NAME_LENGTH) {
        return NULL;
    }
    return wideToString(env, buffer, size);
}

// Returns the SearchList value of the given registry key or NULL if it is not set.
static jstring readSearchList(JNIEnv* env, LPCWSTR subKey, int* found) {
    *found = 0;
    for (int tries = 0; tries < MAX_TRIES; tries++) {
        DWORD size = 0;
        LSTATUS status = RegGetValueW(HKEY_LOCAL_MACHINE, subKey, L"SearchList", RRF_RT_REG_SZ, NULL, NULL, &size);
        if (status != ERROR_SUCCESS || size < sizeof(WCHAR) || size > MAX_SEARCH_LIST_BYTES) {
            return NULL;
        }
        WCHAR* buffer = (WCHAR*) malloc(size);
        if (buffer == NULL) {
            throwOutOfMemoryError(env);
            return NULL;
        }
        // RegGetValueW makes sure REG_SZ values are null terminated.
        status = RegGetValueW(HKEY_LOCAL_MACHINE, subKey, L"SearchList", RRF_RT_REG_SZ, NULL, buffer, &size);
        if (status == ERROR_MORE_DATA) {
            // The value was changed in between, try again.
            free(buffer);
            continue;
        }
        if (status != ERROR_SUCCESS) {
            free(buffer);
            return NULL;
        }
        size_t length = wcsnlen(buffer, size / sizeof(WCHAR));
        jstring result = NULL;
        if (length > 0) {
            result = wideToString(env, buffer, length);
            *found = result != NULL;
        }
        free(buffer);
        return result;
    }
    return NULL;
}

static jstring netty_resolver_dns_windows_globalSearchList(JNIEnv* env, jclass clazz) {
    int found = 0;
    // The group policy setting takes precedence over the local one.
    jstring result = readSearchList(env, L"SOFTWARE\\Policies\\Microsoft\\Windows NT\\DNSClient", &found);
    if (found || (*env)->ExceptionCheck(env)) {
        return result;
    }
    return readSearchList(env, L"SYSTEM\\CurrentControlSet\\Services\\Tcpip\\Parameters", &found);
}

// JNI Registered Methods End

// JNI Method Registration Table Begin

static const JNINativeMethod fixedMethodTable[] = {
  { "primaryDnsSuffix", "()Ljava/lang/String;", (void *) netty_resolver_dns_windows_primaryDnsSuffix },
  { "globalSearchList", "()Ljava/lang/String;", (void *) netty_resolver_dns_windows_globalSearchList }
};
static const jint fixedMethodTableSize = sizeof(fixedMethodTable) / sizeof(fixedMethodTable[0]);

static JNINativeMethod* createDynamicMethodsTable(const char* packagePrefix) {
    char* dynamicTypeName = NULL;
    size_t size = sizeof(JNINativeMethod) * (fixedMethodTableSize + 1);
    JNINativeMethod* dynamicMethods = malloc(size);
    if (dynamicMethods == NULL) {
        return NULL;
    }
    memset(dynamicMethods, 0, size);
    memcpy(dynamicMethods, fixedMethodTable, sizeof(fixedMethodTable));

    dynamicTypeName = netty_jni_util_prepend(packagePrefix, NETWORK_ADAPTER_CLASSNAME ";");
    if (dynamicTypeName == NULL) {
        goto error;
    }
    JNINativeMethod* dynamicMethod = &dynamicMethods[fixedMethodTableSize];
    dynamicMethod->name = "adapters";
    dynamicMethod->signature = netty_jni_util_prepend("()[L", dynamicTypeName);
    netty_jni_util_free_dynamic_name(&dynamicTypeName);
    if (dynamicMethod->signature == NULL) {
        goto error;
    }
    dynamicMethod->fnPtr = (void *) netty_resolver_dns_windows_adapters;
    return dynamicMethods;
error:
    netty_jni_util_free_dynamic_methods_table(dynamicMethods, fixedMethodTableSize, fixedMethodTableSize + 1);
    return NULL;
}

// JNI Method Registration Table End

static void netty_resolver_dns_native_windows_JNI_OnUnLoad(JNIEnv* env) {
    NETTY_JNI_UTIL_UNLOAD_CLASS(env, byteArrayClass);
    NETTY_JNI_UTIL_UNLOAD_CLASS(env, stringClass);
    NETTY_JNI_UTIL_UNLOAD_CLASS_WEAK(env, networkAdapterClassWeak);
    netty_jni_util_unregister_natives(env, staticPackagePrefix, PROVIDER_CLASSNAME);

    if (staticPackagePrefix != NULL) {
        free((void *) staticPackagePrefix);
        staticPackagePrefix = NULL;
    }
}

// IMPORTANT: If you add any NETTY_JNI_UTIL_LOAD_CLASS or NETTY_JNI_UTIL_FIND_CLASS calls you also need to update
//            WindowsDnsServerAddressStreamProvider to reflect that.
static jint netty_resolver_dns_native_windows_JNI_OnLoad(JNIEnv* env, char const* packagePrefix) {
    int ret = JNI_ERR;
    int providerRegistered = 0;
    char* nettyClassName = NULL;
    jclass networkAdapterClass = NULL;

    // Register the methods which are not referenced by static member variables
    JNINativeMethod* dynamicMethods = createDynamicMethodsTable(packagePrefix);
    if (dynamicMethods == NULL) {
        goto done;
    }
    if (netty_jni_util_register_natives(env,
            packagePrefix,
            PROVIDER_CLASSNAME,
            dynamicMethods, fixedMethodTableSize + 1) != 0) {
        goto done;
    }
    providerRegistered = 1;

    nettyClassName = netty_jni_util_prepend(packagePrefix, NETWORK_ADAPTER_CLASSNAME);
    if (nettyClassName == NULL) {
        goto done;
    }
    NETTY_JNI_UTIL_LOAD_CLASS_WEAK(env, networkAdapterClassWeak, nettyClassName, done);
    netty_jni_util_free_dynamic_name(&nettyClassName);

    NETTY_JNI_UTIL_NEW_LOCAL_FROM_WEAK(env, networkAdapterClass, networkAdapterClassWeak, done);
    NETTY_JNI_UTIL_GET_METHOD(env, networkAdapterClass, networkAdapterCtorId, "<init>",
            "([[BLjava/lang/String;[Ljava/lang/String;II)V", done);

    NETTY_JNI_UTIL_LOAD_CLASS(env, byteArrayClass, "[B", done);
    NETTY_JNI_UTIL_LOAD_CLASS(env, stringClass, "java/lang/String", done);

    staticPackagePrefix = packagePrefix;

    ret = NETTY_JNI_UTIL_JNI_VERSION;
done:
    if (ret == JNI_ERR) {
        if (providerRegistered == 1) {
            netty_jni_util_unregister_natives(env, packagePrefix, PROVIDER_CLASSNAME);
        }
        NETTY_JNI_UTIL_UNLOAD_CLASS(env, byteArrayClass);
        NETTY_JNI_UTIL_UNLOAD_CLASS(env, stringClass);
        NETTY_JNI_UTIL_UNLOAD_CLASS_WEAK(env, networkAdapterClassWeak);
    }
    netty_jni_util_free_dynamic_methods_table(dynamicMethods, fixedMethodTableSize, fixedMethodTableSize + 1);
    free(nettyClassName);

    NETTY_JNI_UTIL_DELETE_LOCAL(env, networkAdapterClass);

    return ret;
}

// Invoked by the JVM when statically linked
JNIEXPORT jint JNI_OnLoad_netty_resolver_dns_native_windows(JavaVM* vm, void* reserved) {
    return netty_jni_util_JNI_OnLoad(vm, reserved, "netty_resolver_dns_native_windows",
            netty_resolver_dns_native_windows_JNI_OnLoad);
}

// Invoked by the JVM when statically linked
JNIEXPORT void JNI_OnUnload_netty_resolver_dns_native_windows(JavaVM* vm, void* reserved) {
    netty_jni_util_JNI_OnUnload(vm, reserved, netty_resolver_dns_native_windows_JNI_OnUnLoad);
}

#ifndef NETTY_BUILD_STATIC
JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* reserved) {
    return netty_jni_util_JNI_OnLoad(vm, reserved, "netty_resolver_dns_native_windows",
            netty_resolver_dns_native_windows_JNI_OnLoad);
}

JNIEXPORT void JNI_OnUnload(JavaVM* vm, void* reserved) {
    netty_jni_util_JNI_OnUnload(vm, reserved, netty_resolver_dns_native_windows_JNI_OnUnLoad);
}
#endif /* NETTY_BUILD_STATIC */
