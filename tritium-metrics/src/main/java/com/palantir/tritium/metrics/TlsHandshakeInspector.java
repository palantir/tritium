/*
 * (c) Copyright 2026 Palantir Technologies Inc. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.palantir.tritium.metrics;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.util.Locale;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SSLSession;
import org.jspecify.annotations.Nullable;

/**
 * Resolves the negotiated TLS key exchange named group.
 *
 * <p>On JDK 28+, prefers {@code ExtendedSSLSession.getNamedGroup()} (JDK-8388519) via a one-time
 * {@link MethodHandle} lookup for providers that implement it.
 *
 * <p>On earlier JDKs (or JDK 28+ providers whose session inherits the default {@code UnsupportedOperationException}),
 * passively inspects plaintext server-to-client TLS handshake bytes observed on
 * {@link javax.net.ssl.SSLEngine} ({@code wrap} output in server mode, {@code unwrap} input in client mode):
 * <ul>
 *   <li>TLS 1.3 {@code ServerHello} ({@code key_share} extension {@code 0x0033}, {@code pre_shared_key}
 *       {@code 0x0029}, and skipping {@code HelloRetryRequest})</li>
 *   <li>TLS 1.2 {@code ServerKeyExchange} ({@code named_curve} ECDHE and ECDHE-PSK groups),
 *       abbreviated/resumed handshakes, and static RSA fallback</li>
 * </ul>
 *
 * <p>All reads stream directly via index-based {@link ByteBuffer#get(int)} calls without allocating message
 * buffers, skipping extension bodies (such as hybrid ML-KEM key shares) and PSK identity hints in O(1).
 * Once the key exchange is determined (or parsing cannot proceed), further records on the connection are ignored
 * via a single volatile boolean check.
 */
final class TlsHandshakeInspector {

    static final String KEY_EXCHANGE_PSK = "psk";
    static final String KEY_EXCHANGE_RESUMED = "resumed";
    static final String KEY_EXCHANGE_RSA = "rsa";
    static final String KEY_EXCHANGE_UNKNOWN = "unknown";

    private static final @Nullable MethodHandle SESSION_GET_NAMED_GROUP = lookupGetNamedGroup();

    private static final int CONTENT_TYPE_CHANGE_CIPHER_SPEC = 0x14;
    private static final int CONTENT_TYPE_HANDSHAKE = 0x16;

    private static final int HANDSHAKE_SERVER_HELLO = 0x02;
    private static final int HANDSHAKE_CERTIFICATE = 0x0b;
    private static final int HANDSHAKE_SERVER_KEY_EXCHANGE = 0x0c;
    private static final int HANDSHAKE_SERVER_HELLO_DONE = 0x0e;

    private static final int EXT_PRE_SHARED_KEY = 0x0029;
    private static final int EXT_SUPPORTED_VERSIONS = 0x002b;
    private static final int EXT_KEY_SHARE = 0x0033;

    private static final int TLS_1_3_VERSION = 0x0304;
    private static final int EC_CURVE_TYPE_NAMED_CURVE = 0x03;

    // ServerHello streaming parser states
    private static final int SH_IGNORE = 0;
    private static final int SH_LEGACY_VERSION = 1;
    private static final int SH_RANDOM = 2;
    private static final int SH_SESSION_ID_LEN = 3;
    private static final int SH_SKIP_SESSION_ID = 4;
    private static final int SH_CIPHER_SUITE_0 = 5;
    private static final int SH_CIPHER_SUITE_1 = 6;
    private static final int SH_COMPRESSION = 7;
    private static final int SH_EXTS_LEN_0 = 8;
    private static final int SH_EXTS_LEN_1 = 9;
    private static final int SH_EXT_TYPE_0 = 10;
    private static final int SH_EXT_TYPE_1 = 11;
    private static final int SH_EXT_LEN_0 = 12;
    private static final int SH_EXT_LEN_1 = 13;
    private static final int SH_EXT_VAL_0 = 14;
    private static final int SH_EXT_VAL_1 = 15;
    private static final int SH_SKIP_EXT_BODY = 16;

    // ServerKeyExchange streaming parser states
    private static final int SKE_IGNORE = 0;
    private static final int SKE_PSK_HINT_LEN_0 = 1;
    private static final int SKE_PSK_HINT_LEN_1 = 2;
    private static final int SKE_SKIP_PSK_HINT = 3;
    private static final int SKE_CURVE_TYPE = 4;
    private static final int SKE_GROUP_0 = 5;
    private static final int SKE_GROUP_1 = 6;

    // RFC 8446 Section 4.1.3: SHA-256("HelloRetryRequest")
    private static final byte[] HELLO_RETRY_REQUEST_RANDOM = {
        (byte) 0xCF, (byte) 0x21, (byte) 0xAD, (byte) 0x74,
        (byte) 0xE5, (byte) 0x9A, (byte) 0x61, (byte) 0x11,
        (byte) 0xBE, (byte) 0x1D, (byte) 0x8C, (byte) 0x02,
        (byte) 0x1E, (byte) 0x65, (byte) 0xB8, (byte) 0x91,
        (byte) 0xC2, (byte) 0xA2, (byte) 0x11, (byte) 0x16,
        (byte) 0x7A, (byte) 0xBB, (byte) 0x8C, (byte) 0x5E,
        (byte) 0x07, (byte) 0x9E, (byte) 0x09, (byte) 0xE2,
        (byte) 0xC8, (byte) 0xA8, (byte) 0x33, (byte) 0x9C
    };

    // Inclusive [low, high] IANA code point ranges for TLS 1.2 ECDHE (non-PSK) cipher suites.
    private static final int[] ECDHE_CIPHER_RANGES = {
        0xC006, 0xC019,
        0xC023, 0xC032,
        0xC048, 0xC04F,
        0xC05C, 0xC063,
        0xC072, 0xC079,
        0xC086, 0xC08D,
        0xC0AC, 0xC0AF,
        0xCCA8, 0xCCA9
    };

    private int recordHeaderPos;
    private int recordContentType = -1;
    private int recordHeaderLen;
    private int recordRemaining;

    private int handshakeHeaderPos;
    private int handshakeMsgType = -1;
    private int handshakeHeaderLen;
    private int handshakeRemaining;

    // ServerHello streaming state
    private int shState = SH_IGNORE;
    private int shSkipRemaining;
    private int shRandomIdx;
    private boolean shMatchesHrr;
    private boolean shIsHrr;
    private boolean shHeaderComplete;
    private int shCipherSuite = -1;
    private int shExtsRemaining;
    private int shExtType;
    private int shExtLen;
    private int shExtVal;
    private boolean shIsTls13;
    private boolean shHasPreSharedKey;
    private int shKeyShareGroup = -1;

    // ServerKeyExchange streaming state
    private int skeState = SKE_IGNORE;
    private int skeSkipRemaining;
    private int skeGroup;

    private boolean sawTls12ServerHello;
    private int tls12CipherSuite = -1;
    private boolean sawCertificate;
    private volatile boolean done;

    private volatile @Nullable String keyExchange;

    static boolean hasSessionNamedGroupApi() {
        return SESSION_GET_NAMED_GROUP != null;
    }

    static @Nullable MethodHandle sessionGetNamedGroupHandle() {
        return SESSION_GET_NAMED_GROUP;
    }

    static boolean isPostQuantumKeyExchange(@Nullable String keyExchange) {
        return switch (normalizeNamedGroup(keyExchange)) {
            case "MLKEM512", "MLKEM768", "MLKEM1024", "SecP256r1MLKEM768", "X25519MLKEM768", "SecP384r1MLKEM1024" ->
                true;
            default -> false;
        };
    }

    static String resolveFromSession(SSLSession session, @Nullable String protocol, @Nullable String cipherSuite) {
        return resolveFromSession(session, protocol, cipherSuite, SESSION_GET_NAMED_GROUP);
    }

    static String resolveFromSession(
            SSLSession session,
            @Nullable String protocol,
            @Nullable String cipherSuite,
            @Nullable MethodHandle getNamedGroupHandle) {
        String resolved = tryResolveFromSession(session, protocol, cipherSuite, getNamedGroupHandle);
        return resolved != null ? resolved : KEY_EXCHANGE_UNKNOWN;
    }

    /**
     * Attempts to resolve the key exchange via {@code ExtendedSSLSession.getNamedGroup()}.
     *
     * @return the resolved key exchange tag, or {@code null} if the session does not support the API
     *     (missing handle, non-{@link ExtendedSSLSession}, or {@link UnsupportedOperationException})
     */
    static @Nullable String tryResolveFromSession(
            SSLSession session,
            @Nullable String protocol,
            @Nullable String cipherSuite,
            @Nullable MethodHandle getNamedGroupHandle) {
        if (getNamedGroupHandle == null || !(session instanceof ExtendedSSLSession extendedSession)) {
            return null;
        }
        try {
            String namedGroup = (String) getNamedGroupHandle.invokeExact(extendedSession);
            return resolveFromSessionNamedGroup(namedGroup, protocol, cipherSuite);
        } catch (UnsupportedOperationException _e) {
            return null;
        } catch (Throwable t) {
            if (t instanceof Error error) {
                throw error;
            }
            return KEY_EXCHANGE_UNKNOWN;
        }
    }

    private static String resolveFromSessionNamedGroup(
            @Nullable String namedGroup, @Nullable String protocol, @Nullable String cipherSuite) {
        if (namedGroup != null && !namedGroup.isEmpty()) {
            return normalizeNamedGroup(namedGroup);
        }
        if ("TLSv1.3".equals(protocol)) {
            return KEY_EXCHANGE_PSK;
        }
        if ("TLSv1.2".equals(protocol) && cipherSuite != null && cipherSuite.startsWith("TLS_ECDHE_")) {
            // Full ECDHE handshakes require a named group. RSA and DHE can lack one without being resumed.
            return KEY_EXCHANGE_RESUMED;
        }
        return KEY_EXCHANGE_UNKNOWN;
    }

    private static @Nullable MethodHandle lookupGetNamedGroup() {
        try {
            return MethodHandles.publicLookup()
                    .findVirtual(ExtendedSSLSession.class, "getNamedGroup", MethodType.methodType(String.class));
        } catch (Throwable _e) {
            // This runs during class initialization, where any failure (not only the missing method before JDK 28)
            // would leave the class unloadable and break every instrumented SSLEngine. Fall back to inspection.
            return null;
        }
    }

    boolean isDone() {
        return done;
    }

    void inspectServerFlight(ByteBuffer buffer, int startPos, int endPos) {
        if (done || startPos >= endPos) {
            return;
        }
        synchronized (this) {
            inspectServerFlightLocked(buffer, startPos, endPos);
        }
    }

    private void inspectServerFlightLocked(ByteBuffer buffer, int startPos, int endPos) {
        int pos = startPos;
        while (pos < endPos && !done) {
            if (recordRemaining == 0) {
                pos = readRecordHeader(buffer, pos, endPos);
                if (recordHeaderPos != 0) {
                    return;
                }
                continue;
            }
            int chunk = Math.min(recordRemaining, endPos - pos);
            if (recordContentType == CONTENT_TYPE_HANDSHAKE) {
                feedHandshakeBytes(buffer, pos, pos + chunk);
            }
            pos += chunk;
            recordRemaining -= chunk;
        }
    }

    private int readRecordHeader(ByteBuffer buffer, int startPos, int endPos) {
        int pos = startPos;
        while (pos < endPos && recordHeaderPos < 5) {
            int nextByte = buffer.get(pos++) & 0xFF;
            switch (recordHeaderPos) {
                case 0 -> recordContentType = nextByte;
                case 3 -> recordHeaderLen = nextByte << 8;
                case 4 -> recordHeaderLen |= nextByte;
                default -> {}
            }
            recordHeaderPos++;
        }
        if (recordHeaderPos < 5) {
            return pos;
        }
        recordRemaining = recordHeaderLen;
        recordHeaderLen = 0;
        recordHeaderPos = 0;

        if (recordContentType == CONTENT_TYPE_CHANGE_CIPHER_SPEC && sawTls12ServerHello) {
            // In TLS 1.2, ChangeCipherSpec marks the switch to encrypted handshake records.
            // If no Certificate or ServerKeyExchange preceded it, this is an abbreviated resumption.
            if (!sawCertificate && keyExchange == null) {
                keyExchange = KEY_EXCHANGE_RESUMED;
            }
            done = true;
        }
        return pos;
    }

    synchronized void reset() {
        recordHeaderPos = 0;
        recordContentType = -1;
        recordHeaderLen = 0;
        recordRemaining = 0;
        handshakeHeaderPos = 0;
        handshakeMsgType = -1;
        handshakeHeaderLen = 0;
        handshakeRemaining = 0;
        resetServerHelloState();
        skeState = SKE_IGNORE;
        skeSkipRemaining = 0;
        skeGroup = 0;
        sawTls12ServerHello = false;
        tls12CipherSuite = -1;
        sawCertificate = false;
        done = false;
        keyExchange = null;
    }

    /**
     * Marks the current handshake as uninspectable (for example, encrypted TLS 1.2 renegotiation),
     * clearing any previously observed key exchange so stale values are never reported.
     */
    synchronized void markUninspectable() {
        reset();
        done = true;
    }

    String resolveKeyExchange(@Nullable String cipherSuite) {
        String observed = keyExchange;
        if (observed != null) {
            return observed;
        }
        synchronized (this) {
            String current = keyExchange;
            if (current != null) {
                return current;
            }
            if (sawTls12ServerHello && sawCertificate && cipherSuite != null && cipherSuite.startsWith("TLS_RSA_")) {
                return KEY_EXCHANGE_RSA;
            }
            return KEY_EXCHANGE_UNKNOWN;
        }
    }

    private void feedHandshakeBytes(ByteBuffer buffer, int start, int end) {
        int pos = start;
        while (pos < end && !done) {
            if (handshakeRemaining == 0) {
                pos = readHandshakeHeader(buffer, pos, end);
                if (handshakeHeaderPos != 0) {
                    return;
                }
                continue;
            }
            int chunk = Math.min(handshakeRemaining, end - pos);
            if (handshakeMsgType == HANDSHAKE_SERVER_HELLO) {
                feedServerHelloBytes(buffer, pos, pos + chunk);
            } else if (handshakeMsgType == HANDSHAKE_SERVER_KEY_EXCHANGE) {
                feedServerKeyExchangeBytes(buffer, pos, pos + chunk);
            }
            pos += chunk;
            handshakeRemaining -= chunk;
            if (!done && handshakeRemaining == 0) {
                finishHandshakeMessage();
            }
        }
    }

    private int readHandshakeHeader(ByteBuffer buffer, int start, int end) {
        int pos = start;
        while (pos < end && handshakeHeaderPos < 4) {
            int nextByte = buffer.get(pos++) & 0xFF;
            switch (handshakeHeaderPos) {
                case 0 -> handshakeMsgType = nextByte;
                case 1 -> handshakeHeaderLen = nextByte << 16;
                case 2 -> handshakeHeaderLen |= nextByte << 8;
                case 3 -> handshakeHeaderLen |= nextByte;
                default -> {}
            }
            handshakeHeaderPos++;
        }
        if (handshakeHeaderPos < 4) {
            return pos;
        }
        handshakeRemaining = handshakeHeaderLen;
        handshakeHeaderLen = 0;
        handshakeHeaderPos = 0;
        startHandshakeMessage(handshakeMsgType);
        if (!done && handshakeRemaining == 0) {
            finishHandshakeMessage();
        }
        return pos;
    }

    private void startHandshakeMessage(int msgType) {
        if (msgType == HANDSHAKE_SERVER_HELLO) {
            resetServerHelloState();
            shState = SH_LEGACY_VERSION;
            shSkipRemaining = 2;
            shMatchesHrr = true;
        } else if (msgType == HANDSHAKE_CERTIFICATE) {
            sawCertificate = true;
        } else if (msgType == HANDSHAKE_SERVER_KEY_EXCHANGE) {
            skeSkipRemaining = 0;
            skeGroup = 0;
            if (isEcdhePskCipherSuite(tls12CipherSuite)) {
                skeState = SKE_PSK_HINT_LEN_0;
            } else if (isEcdheCipherSuite(tls12CipherSuite)) {
                skeState = SKE_CURVE_TYPE;
            } else {
                skeState = SKE_IGNORE;
                done = true;
            }
        }
    }

    private void finishHandshakeMessage() {
        if (handshakeMsgType == HANDSHAKE_SERVER_HELLO) {
            shState = SH_IGNORE;
            if (shIsHrr) {
                // RFC 8446 Section 4.1.3: HelloRetryRequest uses the ServerHello format with a magic random.
                // Ignore it (and any middlebox-compat ChangeCipherSpec) and wait for the real ServerHello.
                return;
            }
            if (!shHeaderComplete) {
                done = true;
                return;
            }
            if (shIsTls13) {
                finishTls13ServerHello(shKeyShareGroup, shHasPreSharedKey);
            } else {
                sawTls12ServerHello = true;
                tls12CipherSuite = shCipherSuite;
            }
        } else if (handshakeMsgType == HANDSHAKE_SERVER_KEY_EXCHANGE) {
            skeState = SKE_IGNORE;
            done = true;
        } else if (handshakeMsgType == HANDSHAKE_SERVER_HELLO_DONE) {
            done = true;
        }
    }

    private void resetServerHelloState() {
        shState = SH_IGNORE;
        shSkipRemaining = 0;
        shRandomIdx = 0;
        shMatchesHrr = false;
        shIsHrr = false;
        shHeaderComplete = false;
        shCipherSuite = -1;
        shExtsRemaining = 0;
        shExtType = 0;
        shExtLen = 0;
        shExtVal = 0;
        shIsTls13 = false;
        shHasPreSharedKey = false;
        shKeyShareGroup = -1;
    }

    private void feedServerHelloBytes(ByteBuffer buffer, int start, int end) {
        int pos = start;
        while (pos < end && shState != SH_IGNORE) {
            switch (shState) {
                case SH_LEGACY_VERSION -> {
                    int skip = Math.min(end - pos, shSkipRemaining);
                    pos += skip;
                    shSkipRemaining -= skip;
                    if (shSkipRemaining == 0) {
                        shState = SH_RANDOM;
                    }
                }
                case SH_RANDOM -> {
                    byte nextByte = buffer.get(pos++);
                    if (nextByte != HELLO_RETRY_REQUEST_RANDOM[shRandomIdx]) {
                        shMatchesHrr = false;
                    }
                    shRandomIdx++;
                    if (shRandomIdx == HELLO_RETRY_REQUEST_RANDOM.length) {
                        if (shMatchesHrr) {
                            shIsHrr = true;
                            shState = SH_IGNORE;
                        } else {
                            shState = SH_SESSION_ID_LEN;
                        }
                    }
                }
                case SH_SESSION_ID_LEN -> {
                    int sessionIdLen = buffer.get(pos++) & 0xFF;
                    if (sessionIdLen > 0) {
                        shSkipRemaining = sessionIdLen;
                        shState = SH_SKIP_SESSION_ID;
                    } else {
                        shState = SH_CIPHER_SUITE_0;
                    }
                }
                case SH_SKIP_SESSION_ID -> {
                    int skip = Math.min(end - pos, shSkipRemaining);
                    pos += skip;
                    shSkipRemaining -= skip;
                    if (shSkipRemaining == 0) {
                        shState = SH_CIPHER_SUITE_0;
                    }
                }
                case SH_CIPHER_SUITE_0 -> {
                    shCipherSuite = (buffer.get(pos++) & 0xFF) << 8;
                    shState = SH_CIPHER_SUITE_1;
                }
                case SH_CIPHER_SUITE_1 -> {
                    shCipherSuite |= buffer.get(pos++) & 0xFF;
                    shState = SH_COMPRESSION;
                }
                case SH_COMPRESSION -> {
                    pos++;
                    shHeaderComplete = true;
                    shState = SH_EXTS_LEN_0;
                }
                case SH_EXTS_LEN_0 -> {
                    shExtsRemaining = (buffer.get(pos++) & 0xFF) << 8;
                    shState = SH_EXTS_LEN_1;
                }
                case SH_EXTS_LEN_1 -> {
                    shExtsRemaining |= buffer.get(pos++) & 0xFF;
                    shState = shExtsRemaining >= 4 ? SH_EXT_TYPE_0 : SH_IGNORE;
                }
                case SH_EXT_TYPE_0 -> {
                    shExtType = (buffer.get(pos++) & 0xFF) << 8;
                    shExtsRemaining--;
                    shState = SH_EXT_TYPE_1;
                }
                case SH_EXT_TYPE_1 -> {
                    shExtType |= buffer.get(pos++) & 0xFF;
                    shExtsRemaining--;
                    shState = SH_EXT_LEN_0;
                }
                case SH_EXT_LEN_0 -> {
                    shExtLen = (buffer.get(pos++) & 0xFF) << 8;
                    shExtsRemaining--;
                    shState = SH_EXT_LEN_1;
                }
                case SH_EXT_LEN_1 -> {
                    shExtLen |= buffer.get(pos++) & 0xFF;
                    shExtsRemaining--;
                    if (shExtLen > shExtsRemaining) {
                        shState = SH_IGNORE;
                    } else if ((shExtType == EXT_SUPPORTED_VERSIONS && shExtLen == 2)
                            || (shExtType == EXT_KEY_SHARE && shExtLen >= 2)) {
                        shState = SH_EXT_VAL_0;
                    } else {
                        if (shExtType == EXT_PRE_SHARED_KEY) {
                            shHasPreSharedKey = true;
                        }
                        if (shExtLen == 0) {
                            shState = shExtsRemaining >= 4 ? SH_EXT_TYPE_0 : SH_IGNORE;
                        } else {
                            shSkipRemaining = shExtLen;
                            shExtsRemaining -= shExtLen;
                            shState = SH_SKIP_EXT_BODY;
                        }
                    }
                }
                case SH_EXT_VAL_0 -> {
                    shExtVal = (buffer.get(pos++) & 0xFF) << 8;
                    shExtsRemaining--;
                    shExtLen--;
                    shState = SH_EXT_VAL_1;
                }
                case SH_EXT_VAL_1 -> {
                    shExtVal |= buffer.get(pos++) & 0xFF;
                    shExtsRemaining--;
                    shExtLen--;
                    if (shExtType == EXT_SUPPORTED_VERSIONS) {
                        shIsTls13 = shExtVal == TLS_1_3_VERSION;
                    } else if (shExtType == EXT_KEY_SHARE) {
                        shKeyShareGroup = shExtVal;
                    }
                    if (shExtLen > 0) {
                        shSkipRemaining = shExtLen;
                        shExtsRemaining -= shExtLen;
                        shState = SH_SKIP_EXT_BODY;
                    } else {
                        shState = shExtsRemaining >= 4 ? SH_EXT_TYPE_0 : SH_IGNORE;
                    }
                }
                case SH_SKIP_EXT_BODY -> {
                    int skip = Math.min(end - pos, shSkipRemaining);
                    pos += skip;
                    shSkipRemaining -= skip;
                    if (shSkipRemaining == 0) {
                        shState = shExtsRemaining >= 4 ? SH_EXT_TYPE_0 : SH_IGNORE;
                    }
                }
                default -> shState = SH_IGNORE;
            }
        }
    }

    private void feedServerKeyExchangeBytes(ByteBuffer buffer, int start, int end) {
        int pos = start;
        while (pos < end && !done && skeState != SKE_IGNORE) {
            switch (skeState) {
                case SKE_PSK_HINT_LEN_0 -> {
                    skeSkipRemaining = (buffer.get(pos++) & 0xFF) << 8;
                    skeState = SKE_PSK_HINT_LEN_1;
                }
                case SKE_PSK_HINT_LEN_1 -> {
                    skeSkipRemaining |= buffer.get(pos++) & 0xFF;
                    skeState = skeSkipRemaining > 0 ? SKE_SKIP_PSK_HINT : SKE_CURVE_TYPE;
                }
                case SKE_SKIP_PSK_HINT -> {
                    int skip = Math.min(end - pos, skeSkipRemaining);
                    pos += skip;
                    skeSkipRemaining -= skip;
                    if (skeSkipRemaining == 0) {
                        skeState = SKE_CURVE_TYPE;
                    }
                }
                case SKE_CURVE_TYPE -> {
                    // RFC 8422 Section 5.4: ServerECDHParams starts with curve_type(1) = named_curve(3), namedcurve(2)
                    if ((buffer.get(pos++) & 0xFF) == EC_CURVE_TYPE_NAMED_CURVE) {
                        skeState = SKE_GROUP_0;
                    } else {
                        skeState = SKE_IGNORE;
                        done = true;
                    }
                }
                case SKE_GROUP_0 -> {
                    skeGroup = (buffer.get(pos++) & 0xFF) << 8;
                    skeState = SKE_GROUP_1;
                }
                case SKE_GROUP_1 -> {
                    skeGroup |= buffer.get(pos++) & 0xFF;
                    keyExchange = namedGroupName(skeGroup);
                    skeState = SKE_IGNORE;
                    done = true;
                }
                default -> {
                    skeState = SKE_IGNORE;
                    done = true;
                }
            }
        }
    }

    private void finishTls13ServerHello(int keyShareGroup, boolean hasPreSharedKey) {
        if (keyShareGroup >= 0) {
            keyExchange = namedGroupName(keyShareGroup);
        } else if (hasPreSharedKey) {
            keyExchange = KEY_EXCHANGE_PSK;
        } else {
            keyExchange = KEY_EXCHANGE_UNKNOWN;
        }
        done = true;
    }

    private static boolean isEcdhePskCipherSuite(int cipherSuiteId) {
        // RFC 5489 (0xC033-0xC03B), RFC 7905 (0xCCAC), RFC 8442 (0xD001-0xD003, 0xD005)
        return (cipherSuiteId >= 0xC033 && cipherSuiteId <= 0xC03B)
                || cipherSuiteId == 0xCCAC
                || cipherSuiteId == 0xD001
                || cipherSuiteId == 0xD002
                || cipherSuiteId == 0xD003
                || cipherSuiteId == 0xD005;
    }

    private static boolean isEcdheCipherSuite(int cipherSuiteId) {
        for (int i = 0; i < ECDHE_CIPHER_RANGES.length; i += 2) {
            if (cipherSuiteId >= ECDHE_CIPHER_RANGES[i] && cipherSuiteId <= ECDHE_CIPHER_RANGES[i + 1]) {
                return true;
            }
        }
        return false;
    }

    /**
     * Maps IANA TLS Supported Groups code points to canonical JSSE/IANA names.
     * Unrecognized code points return {@link #KEY_EXCHANGE_UNKNOWN} to keep metric cardinality bounded.
     */
    static String namedGroupName(int id) {
        return switch (id) {
            case 0x0017 -> "secp256r1";
            case 0x0018 -> "secp384r1";
            case 0x0019 -> "secp521r1";
            case 0x001d -> "x25519";
            case 0x001e -> "x448";
            case 0x0100 -> "ffdhe2048";
            case 0x0101 -> "ffdhe3072";
            case 0x0102 -> "ffdhe4096";
            case 0x0103 -> "ffdhe6144";
            case 0x0104 -> "ffdhe8192";
            case 0x0200 -> "MLKEM512";
            case 0x0201 -> "MLKEM768";
            case 0x0202 -> "MLKEM1024";
            case 0x11eb -> "SecP256r1MLKEM768";
            case 0x11ec -> "X25519MLKEM768";
            case 0x11ed -> "SecP384r1MLKEM1024";
            default -> KEY_EXCHANGE_UNKNOWN;
        };
    }

    /**
     * Normalizes provider-reported named group strings into the same bounded canonical vocabulary as
     * {@link #namedGroupName(int)}. Unrecognized names return {@link #KEY_EXCHANGE_UNKNOWN}.
     */
    static String normalizeNamedGroup(@Nullable String namedGroup) {
        if (namedGroup == null || namedGroup.isEmpty()) {
            return KEY_EXCHANGE_UNKNOWN;
        }
        return switch (namedGroup.toLowerCase(Locale.ROOT)) {
            case "secp256r1", "prime256v1", "p-256", "p256" -> "secp256r1";
            case "secp384r1", "p-384", "p384" -> "secp384r1";
            case "secp521r1", "p-521", "p521" -> "secp521r1";
            case "x25519" -> "x25519";
            case "x448" -> "x448";
            case "ffdhe2048" -> "ffdhe2048";
            case "ffdhe3072" -> "ffdhe3072";
            case "ffdhe4096" -> "ffdhe4096";
            case "ffdhe6144" -> "ffdhe6144";
            case "ffdhe8192" -> "ffdhe8192";
            case "mlkem512", "ml-kem-512", "ml_kem_512" -> "MLKEM512";
            case "mlkem768", "ml-kem-768", "ml_kem_768" -> "MLKEM768";
            case "mlkem1024", "ml-kem-1024", "ml_kem_1024" -> "MLKEM1024";
            case "secp256r1mlkem768", "p256_mlkem768" -> "SecP256r1MLKEM768";
            case "x25519mlkem768", "x25519_mlkem768" -> "X25519MLKEM768";
            case "secp384r1mlkem1024", "p384_mlkem1024" -> "SecP384r1MLKEM1024";
            default -> KEY_EXCHANGE_UNKNOWN;
        };
    }
}
