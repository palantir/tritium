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
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SSLSession;
import org.jspecify.annotations.Nullable;

/**
 * Resolves the negotiated TLS key exchange named group.
 *
 * <p>On JDK 28+, prefers {@code ExtendedSSLSession.getNamedGroup()} (JDK-8388519) via a one-time
 * {@link MethodHandle} lookup so callers can avoid allocating an inspector altogether.
 *
 * <p>On earlier JDKs, passively inspects plaintext server-to-client TLS handshake bytes observed on
 * {@link javax.net.ssl.SSLEngine} ({@code wrap} output in server mode, {@code unwrap} input in client mode):
 * <ul>
 *   <li>TLS 1.3 {@code ServerHello} ({@code key_share} extension {@code 0x0033}, {@code pre_shared_key}
 *       {@code 0x0029}, and skipping {@code HelloRetryRequest})</li>
 *   <li>TLS 1.2 {@code ServerKeyExchange} ({@code named_curve} ECDHE groups), abbreviated/resumed handshakes,
 *       and static RSA fallback</li>
 * </ul>
 *
 * <p>All reads use index-based {@link ByteBuffer#get(int)} calls so direct buffers are supported without copying.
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

    private static final int MAX_SERVER_HELLO_BYTES = 16 * 1024;
    private static final int RECORD_HEADER_BYTES = 5;
    private static final int HANDSHAKE_HEADER_BYTES = 4;

    private final byte[] recordHeader = new byte[RECORD_HEADER_BYTES];
    private int recordHeaderPos;
    private int recordContentType = -1;
    private int recordRemaining;

    private final byte[] handshakeHeader = new byte[HANDSHAKE_HEADER_BYTES];
    private int handshakeHeaderPos;
    private int handshakeMsgType = -1;
    private int handshakeRemaining;

    private byte @Nullable [] messageBuf;

    private int messageBufPos;
    private int messageCaptureLimit;

    private boolean sawTls12ServerHello;
    private boolean sawCertificate;
    private volatile boolean done;

    private volatile @Nullable String keyExchange;

    static boolean hasSessionNamedGroupApi() {
        return SESSION_GET_NAMED_GROUP != null;
    }

    static boolean isPostQuantumKeyExchange(@Nullable String keyExchange) {
        return keyExchange != null && keyExchange.contains("MLKEM");
    }

    static String resolveFromSession(SSLSession session, @Nullable String protocol, @Nullable String cipherSuite) {
        return resolveFromSession(session, protocol, cipherSuite, SESSION_GET_NAMED_GROUP);
    }

    static String resolveFromSession(
            SSLSession session,
            @Nullable String protocol,
            @Nullable String cipherSuite,
            @Nullable MethodHandle getNamedGroupHandle) {
        if (getNamedGroupHandle == null || !(session instanceof ExtendedSSLSession extendedSession)) {
            return KEY_EXCHANGE_UNKNOWN;
        }
        try {
            String namedGroup = (String) getNamedGroupHandle.invokeExact(extendedSession);
            return resolveFromSessionNamedGroup(namedGroup, protocol, cipherSuite);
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
            return namedGroup;
        }
        if ("TLSv1.3".equals(protocol)) {
            return KEY_EXCHANGE_PSK;
        }
        if ("TLSv1.2".equals(protocol)) {
            if (cipherSuite != null && cipherSuite.startsWith("TLS_RSA_")) {
                return KEY_EXCHANGE_RSA;
            }
            // JDK 28+ sets the named group to null on the reused session for TLS 1.2 abbreviated resumptions.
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
        int toCopy = Math.min(RECORD_HEADER_BYTES - recordHeaderPos, endPos - pos);
        for (int i = 0; i < toCopy; i++) {
            recordHeader[recordHeaderPos++] = buffer.get(pos++);
        }
        if (recordHeaderPos < RECORD_HEADER_BYTES) {
            return pos;
        }
        recordContentType = recordHeader[0] & 0xFF;
        recordRemaining = ((recordHeader[3] & 0xFF) << 8) | (recordHeader[4] & 0xFF);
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
        recordRemaining = 0;
        handshakeHeaderPos = 0;
        handshakeMsgType = -1;
        handshakeRemaining = 0;
        messageBuf = null;
        messageBufPos = 0;
        messageCaptureLimit = 0;
        sawTls12ServerHello = false;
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
            captureMessageBytes(buffer, pos, chunk);
            pos += chunk;
            handshakeRemaining -= chunk;
            if (!done && handshakeRemaining == 0) {
                finishHandshakeMessage();
            }
        }
    }

    private int readHandshakeHeader(ByteBuffer buffer, int start, int end) {
        int pos = start;
        int toCopy = Math.min(HANDSHAKE_HEADER_BYTES - handshakeHeaderPos, end - pos);
        for (int i = 0; i < toCopy; i++) {
            handshakeHeader[handshakeHeaderPos++] = buffer.get(pos++);
        }
        if (handshakeHeaderPos < HANDSHAKE_HEADER_BYTES) {
            return pos;
        }
        handshakeMsgType = handshakeHeader[0] & 0xFF;
        handshakeRemaining =
                ((handshakeHeader[1] & 0xFF) << 16) | ((handshakeHeader[2] & 0xFF) << 8) | (handshakeHeader[3] & 0xFF);
        handshakeHeaderPos = 0;
        startHandshakeMessage(handshakeMsgType, handshakeRemaining);
        if (handshakeRemaining == 0) {
            finishHandshakeMessage();
        }
        return pos;
    }

    private void captureMessageBytes(ByteBuffer buffer, int pos, int chunk) {
        if (messageBuf == null || messageBufPos >= messageCaptureLimit) {
            return;
        }
        int toCopy = Math.min(chunk, messageCaptureLimit - messageBufPos);
        for (int i = 0; i < toCopy; i++) {
            messageBuf[messageBufPos++] = buffer.get(pos + i);
        }
        if (handshakeMsgType == HANDSHAKE_SERVER_KEY_EXCHANGE && messageBufPos >= 3) {
            parseServerKeyExchange(messageBuf);
            messageBuf = null;
            done = true;
        }
    }

    private void startHandshakeMessage(int msgType, int bodyLength) {
        messageBuf = null;
        messageBufPos = 0;
        messageCaptureLimit = 0;

        if (msgType == HANDSHAKE_SERVER_HELLO) {
            if (bodyLength > MAX_SERVER_HELLO_BYTES) {
                done = true;
                return;
            }
            messageBuf = new byte[bodyLength];
            messageCaptureLimit = bodyLength;
        } else if (msgType == HANDSHAKE_CERTIFICATE) {
            sawCertificate = true;
        } else if (msgType == HANDSHAKE_SERVER_KEY_EXCHANGE) {
            int capture = Math.min(3, bodyLength);
            messageBuf = new byte[capture];
            messageCaptureLimit = capture;
        }
    }

    private void finishHandshakeMessage() {
        byte[] buf = messageBuf;
        messageBuf = null;
        messageBufPos = 0;
        messageCaptureLimit = 0;

        if (handshakeMsgType == HANDSHAKE_SERVER_HELLO) {
            if (buf != null) {
                parseServerHello(buf);
            } else {
                done = true;
            }
        } else if (handshakeMsgType == HANDSHAKE_SERVER_KEY_EXCHANGE) {
            if (buf != null && buf.length >= 3) {
                parseServerKeyExchange(buf);
            }
            done = true;
        } else if (handshakeMsgType == HANDSHAKE_SERVER_HELLO_DONE) {
            done = true;
        }
    }

    private void parseServerHello(byte[] body) {
        // Minimum ServerHello: legacy_version(2) + random(32) + session_id_len(1) + cipher(2) + compression(1) = 38
        if (body.length < 38) {
            done = true;
            return;
        }
        if (isHelloRetryRequest(body)) {
            // RFC 8446 Section 4.1.3: HelloRetryRequest uses the ServerHello format with a magic random.
            // Ignore it (and any middlebox-compat ChangeCipherSpec) and wait for the real ServerHello.
            return;
        }

        int offset = 2 + 32;
        int sessionIdLen = body[offset++] & 0xFF;
        // Skip session_id + cipher_suite (2 bytes) + legacy_compression_method (1 byte)
        offset += sessionIdLen + 3;
        if (offset > body.length) {
            done = true;
            return;
        }
        parseServerHelloExtensions(body, offset);
    }

    private void parseServerHelloExtensions(byte[] body, int startOffset) {
        boolean isTls13 = false;
        boolean hasPreSharedKey = false;
        int keyShareGroup = -1;

        if (startOffset + 2 <= body.length) {
            int extensionsLength = readUint16(body, startOffset);
            int offset = startOffset + 2;
            int extensionsEnd = Math.min(offset + extensionsLength, body.length);
            while (offset + 4 <= extensionsEnd) {
                int extType = readUint16(body, offset);
                int extLen = readUint16(body, offset + 2);
                offset += 4;
                if (offset + extLen > extensionsEnd) {
                    break;
                }
                if (extType == EXT_SUPPORTED_VERSIONS && extLen == 2) {
                    isTls13 = readUint16(body, offset) == TLS_1_3_VERSION;
                } else if (extType == EXT_KEY_SHARE && extLen >= 2) {
                    keyShareGroup = readUint16(body, offset);
                } else if (extType == EXT_PRE_SHARED_KEY) {
                    hasPreSharedKey = true;
                }
                offset += extLen;
            }
        }

        if (isTls13) {
            finishTls13ServerHello(keyShareGroup, hasPreSharedKey);
        } else {
            sawTls12ServerHello = true;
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

    private void parseServerKeyExchange(byte[] prefix) {
        // RFC 8422 Section 5.4: ServerECDHParams starts with curve_type(1) = named_curve(3), namedcurve(2)
        if ((prefix[0] & 0xFF) == EC_CURVE_TYPE_NAMED_CURVE) {
            int groupId = readUint16(prefix, 1);
            keyExchange = namedGroupName(groupId);
        }
    }

    private static boolean isHelloRetryRequest(byte[] body) {
        for (int i = 0; i < HELLO_RETRY_REQUEST_RANDOM.length; i++) {
            if (body[2 + i] != HELLO_RETRY_REQUEST_RANDOM[i]) {
                return false;
            }
        }
        return true;
    }

    private static int readUint16(byte[] buf, int offset) {
        return ((buf[offset] & 0xFF) << 8) | (buf[offset + 1] & 0xFF);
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
}
