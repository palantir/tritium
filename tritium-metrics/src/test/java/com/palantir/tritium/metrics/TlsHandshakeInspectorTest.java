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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.security.Principal;
import java.util.Arrays;
import java.util.List;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class TlsHandshakeInspectorTest {

    private static final byte[] HRR_RANDOM = {
        (byte) 0xCF, (byte) 0x21, (byte) 0xAD, (byte) 0x74,
        (byte) 0xE5, (byte) 0x9A, (byte) 0x61, (byte) 0x11,
        (byte) 0xBE, (byte) 0x1D, (byte) 0x8C, (byte) 0x02,
        (byte) 0x1E, (byte) 0x65, (byte) 0xB8, (byte) 0x91,
        (byte) 0xC2, (byte) 0xA2, (byte) 0x11, (byte) 0x16,
        (byte) 0x7A, (byte) 0xBB, (byte) 0x8C, (byte) 0x5E,
        (byte) 0x07, (byte) 0x9E, (byte) 0x09, (byte) 0xE2,
        (byte) 0xC8, (byte) 0xA8, (byte) 0x33, (byte) 0x9C
    };

    @ParameterizedTest
    @CsvSource({
        "0x11ec, X25519MLKEM768",
        "0x11eb, SecP256r1MLKEM768",
        "0x11ed, SecP384r1MLKEM1024",
        "0x0200, MLKEM512",
        "0x0201, MLKEM768",
        "0x0202, MLKEM1024",
        "0x001d, x25519",
        "0x001e, x448",
        "0x0017, secp256r1",
        "0x0018, secp384r1",
        "0x0019, secp521r1",
        "0x0100, ffdhe2048",
        "0x9999, unknown"
    })
    void parsesTls13ServerHelloKeyShare(String hexGroupId, String expectedName) {
        int groupId = Integer.decode(hexGroupId);
        byte[] record = tlsRecord(0x16, handshakeMessage(0x02, tls13ServerHello(groupId, false)));

        TlsHandshakeInspector inspector = new TlsHandshakeInspector();
        inspector.inspectServerFlight(ByteBuffer.wrap(record), 0, record.length);

        assertThat(inspector.isDone()).isTrue();
        assertThat(inspector.resolveKeyExchange("TLS_AES_256_GCM_SHA384")).isEqualTo(expectedName);
    }

    @Test
    void skipsHelloRetryRequestAndMiddleboxChangeCipherSpec() {
        byte[] hrrRecord = tlsRecord(0x16, handshakeMessage(0x02, helloRetryRequest(0x11ec)));
        byte[] ccsRecord = tlsRecord(0x14, new byte[] {0x01});
        byte[] serverHelloRecord = tlsRecord(0x16, handshakeMessage(0x02, tls13ServerHello(0x11ec, false)));

        TlsHandshakeInspector inspector = new TlsHandshakeInspector();
        inspector.inspectServerFlight(ByteBuffer.wrap(hrrRecord), 0, hrrRecord.length);
        assertThat(inspector.isDone()).isFalse();
        assertThat(inspector.resolveKeyExchange("TLS_AES_256_GCM_SHA384")).isEqualTo("unknown");

        inspector.inspectServerFlight(ByteBuffer.wrap(ccsRecord), 0, ccsRecord.length);
        assertThat(inspector.isDone()).isFalse();

        inspector.inspectServerFlight(ByteBuffer.wrap(serverHelloRecord), 0, serverHelloRecord.length);
        assertThat(inspector.isDone()).isTrue();
        assertThat(inspector.resolveKeyExchange("TLS_AES_256_GCM_SHA384")).isEqualTo("X25519MLKEM768");
    }

    @Test
    void detectsTls13PurePskWhenKeyShareAbsent() {
        byte[] record = tlsRecord(0x16, handshakeMessage(0x02, tls13ServerHello(-1, true)));

        TlsHandshakeInspector inspector = new TlsHandshakeInspector();
        inspector.inspectServerFlight(ByteBuffer.wrap(record), 0, record.length);

        assertThat(inspector.resolveKeyExchange("TLS_AES_128_GCM_SHA256")).isEqualTo("psk");
    }

    @Test
    void reportsGroupForTls13PskWithDheKeyShare() {
        byte[] record = tlsRecord(0x16, handshakeMessage(0x02, tls13ServerHello(0x11ec, true)));

        TlsHandshakeInspector inspector = new TlsHandshakeInspector();
        inspector.inspectServerFlight(ByteBuffer.wrap(record), 0, record.length);

        assertThat(inspector.resolveKeyExchange("TLS_AES_256_GCM_SHA384")).isEqualTo("X25519MLKEM768");
    }

    @Test
    void parsesTls12EcdheServerKeyExchangeAcrossFragmentedRecords() {
        byte[] serverHello = handshakeMessage(0x02, tls12ServerHello());
        byte[] certificate = handshakeMessage(0x0b, new byte[4096]);
        byte[] serverKeyExchange = handshakeMessage(0x0c, ecdheServerKeyExchange(0x001d));
        byte[] serverHelloDone = handshakeMessage(0x0e, new byte[0]);

        byte[] combined = concat(serverHello, certificate, serverKeyExchange, serverHelloDone);
        // Split handshake bytes across multiple small TLS records (e.g., 512 bytes each)
        ByteArrayOutputStream records = new ByteArrayOutputStream();
        for (int i = 0; i < combined.length; i += 512) {
            int len = Math.min(512, combined.length - i);
            byte[] rec = tlsRecord(0x16, Arrays.copyOfRange(combined, i, i + len));
            records.write(rec, 0, rec.length);
        }
        byte[] wire = records.toByteArray();

        TlsHandshakeInspector inspector = new TlsHandshakeInspector();
        // Feed 1 byte at a time to exercise every boundary condition in the state machine
        ByteBuffer buf = ByteBuffer.wrap(wire);
        for (int i = 0; i < wire.length; i++) {
            inspector.inspectServerFlight(buf, i, i + 1);
        }

        assertThat(inspector.resolveKeyExchange("TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"))
                .isEqualTo("x25519");
    }

    @Test
    void detectsTls12AbbreviatedResumption() {
        byte[] serverHello = tlsRecord(0x16, handshakeMessage(0x02, tls12ServerHello()));
        byte[] ccs = tlsRecord(0x14, new byte[] {0x01});

        TlsHandshakeInspector inspector = new TlsHandshakeInspector();
        inspector.inspectServerFlight(ByteBuffer.wrap(serverHello), 0, serverHello.length);
        inspector.inspectServerFlight(ByteBuffer.wrap(ccs), 0, ccs.length);

        assertThat(inspector.resolveKeyExchange("TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384"))
                .isEqualTo("resumed");
    }

    @Test
    void detectsTls12StaticRsaKeyExchange() {
        byte[] serverHello = handshakeMessage(0x02, tls12ServerHello());
        byte[] certificate = handshakeMessage(0x0b, new byte[128]);
        byte[] serverHelloDone = handshakeMessage(0x0e, new byte[0]);
        byte[] wire = tlsRecord(0x16, concat(serverHello, certificate, serverHelloDone));

        TlsHandshakeInspector inspector = new TlsHandshakeInspector();
        inspector.inspectServerFlight(ByteBuffer.wrap(wire), 0, wire.length);

        assertThat(inspector.resolveKeyExchange("TLS_RSA_WITH_AES_256_GCM_SHA384"))
                .isEqualTo("rsa");
    }

    @Test
    void supportsDirectByteBufferWithNonZeroOffset() {
        byte[] record = tlsRecord(0x16, handshakeMessage(0x02, tls13ServerHello(0x11ec, false)));
        ByteBuffer direct = ByteBuffer.allocateDirect(record.length + 32);
        direct.position(17);
        direct.put(record);

        TlsHandshakeInspector inspector = new TlsHandshakeInspector();
        inspector.inspectServerFlight(direct, 17, 17 + record.length);

        assertThat(inspector.resolveKeyExchange("TLS_AES_256_GCM_SHA384")).isEqualTo("X25519MLKEM768");
    }

    @Test
    void resetAndMarkUninspectableClearPriorState() {
        byte[] pq = tlsRecord(0x16, handshakeMessage(0x02, tls13ServerHello(0x11ec, false)));
        byte[] classical = tlsRecord(0x16, handshakeMessage(0x02, tls13ServerHello(0x0017, false)));

        TlsHandshakeInspector inspector = new TlsHandshakeInspector();
        inspector.inspectServerFlight(ByteBuffer.wrap(pq), 0, pq.length);
        assertThat(inspector.resolveKeyExchange("TLS_AES_256_GCM_SHA384")).isEqualTo("X25519MLKEM768");

        inspector.reset();
        inspector.inspectServerFlight(ByteBuffer.wrap(classical), 0, classical.length);
        assertThat(inspector.resolveKeyExchange("TLS_AES_256_GCM_SHA384")).isEqualTo("secp256r1");

        inspector.markUninspectable();
        assertThat(inspector.isDone()).isTrue();
        inspector.inspectServerFlight(ByteBuffer.wrap(pq), 0, pq.length);
        assertThat(inspector.resolveKeyExchange("TLS_AES_256_GCM_SHA384")).isEqualTo("unknown");
    }

    @Test
    void malformedInputSafelyResolvesToUnknown() {
        byte[] truncatedServerHello = tlsRecord(0x16, handshakeMessage(0x02, new byte[] {0x03, 0x03, 0x01}));

        TlsHandshakeInspector inspector = new TlsHandshakeInspector();
        inspector.inspectServerFlight(ByteBuffer.wrap(truncatedServerHello), 0, truncatedServerHello.length);

        assertThat(inspector.resolveKeyExchange("TLS_AES_256_GCM_SHA384")).isEqualTo("unknown");
    }

    @Test
    void resolvesFromSessionNamedGroupApiWhenAvailable() throws Exception {
        MethodHandle handle = MethodHandles.lookup()
                .findVirtual(FakeJdk28Session.class, "getNamedGroup", MethodType.methodType(String.class))
                .asType(MethodType.methodType(String.class, ExtendedSSLSession.class));

        FakeJdk28Session session = mock(FakeJdk28Session.class);

        when(session.getNamedGroup()).thenReturn("X25519MLKEM768");
        assertThat(TlsHandshakeInspector.resolveFromSession(session, "TLSv1.3", "TLS_AES_256_GCM_SHA384", handle))
                .isEqualTo("X25519MLKEM768");

        when(session.getNamedGroup()).thenReturn("secp256r1");
        assertThat(TlsHandshakeInspector.resolveFromSession(
                        session, "TLSv1.2", "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384", handle))
                .isEqualTo("secp256r1");

        // TLS 1.3 with null named group corresponds to pure PSK (psk_ke).
        when(session.getNamedGroup()).thenReturn(null);
        assertThat(TlsHandshakeInspector.resolveFromSession(session, "TLSv1.3", "TLS_AES_256_GCM_SHA384", handle))
                .isEqualTo("psk");

        // Unknown protocol with null named group falls back to unknown.
        assertThat(TlsHandshakeInspector.resolveFromSession(
                        session, "TLSv1.1", "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384", handle))
                .isEqualTo("unknown");

        // Non-ExtendedSSLSession or missing MethodHandle falls back to unknown.
        assertThat(TlsHandshakeInspector.resolveFromSession(
                        mock(SSLSession.class), "TLSv1.3", "TLS_AES_256_GCM_SHA384", handle))
                .isEqualTo("unknown");
        assertThat(TlsHandshakeInspector.resolveFromSession(session, "TLSv1.3", "TLS_AES_256_GCM_SHA384", null))
                .isEqualTo("unknown");

        // Runtime failure from MethodHandle safely falls back to unknown.
        when(session.getNamedGroup()).thenThrow(new IllegalStateException("boom"));
        assertThat(TlsHandshakeInspector.resolveFromSession(session, "TLSv1.3", "TLS_AES_256_GCM_SHA384", handle))
                .isEqualTo("unknown");
    }

    @ParameterizedTest
    @CsvSource({
        "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384, resumed",
        "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384, resumed",
        "TLS_DHE_RSA_WITH_AES_256_GCM_SHA384, unknown",
        "TLS_DHE_DSS_WITH_AES_256_GCM_SHA384, unknown",
        "TLS_RSA_WITH_AES_256_GCM_SHA384, unknown"
    })
    void resolvesTls12SessionWithoutNamedGroup(String cipherSuite, String expected) throws Exception {
        MethodHandle handle = MethodHandles.lookup()
                .findVirtual(FakeJdk28Session.class, "getNamedGroup", MethodType.methodType(String.class))
                .asType(MethodType.methodType(String.class, ExtendedSSLSession.class));
        FakeJdk28Session session = mock(FakeJdk28Session.class);
        when(session.getNamedGroup()).thenReturn(null);

        assertThat(TlsHandshakeInspector.resolveFromSession(session, "TLSv1.2", cipherSuite, handle))
                .isEqualTo(expected);
    }

    abstract static class FakeJdk28Session extends ExtendedSSLSession {
        public abstract @Nullable String getNamedGroup();
    }

    @ParameterizedTest
    @CsvSource({
        "TLSv1.3, X25519MLKEM768, false",
        "TLSv1.3, SecP256r1MLKEM768, false",
        "TLSv1.3, SecP384r1MLKEM1024, false",
        "TLSv1.3, MLKEM512, false",
        "TLSv1.3, MLKEM768, false",
        "TLSv1.3, MLKEM1024, false",
        "TLSv1.3, x25519, true",
        "TLSv1.3, secp256r1, true",
        "TLSv1.3, psk, true",
        "TLSv1.3, unknown, false",
        "TLSv1.2, secp256r1, true",
        "TLSv1.2, resumed, true",
        "TLSv1.2, rsa, true",
        "TLSv1.2, unknown, true"
    })
    void logsOnlyKnownNonPostQuantumHandshakes(String protocol, String keyExchange, boolean expected) {
        assertThat(NonPostQuantumHandshake.shouldLog(protocol, keyExchange)).isEqualTo(expected);
    }

    @Test
    void extractsUnsafePeerMetadataForNonPostQuantumLogging() throws Exception {
        ExtendedSSLSession session = mock(ExtendedSSLSession.class);
        Principal principal = () -> "CN=legacy-client";
        when(session.getPeerPrincipal()).thenReturn(principal);
        when(session.getRequestedServerNames()).thenReturn(List.of(new SNIHostName("example.internal")));
        when(session.getPeerHost()).thenReturn("10.0.0.1");
        when(session.getPeerPort()).thenReturn(54321);

        assertThat(NonPostQuantumHandshake.getPeerPrincipalName(session)).isEqualTo("CN=legacy-client");
        assertThat(NonPostQuantumHandshake.getRequestedServerNames(session)).containsExactly("example.internal");

        NonPostQuantumHandshake.maybeLog(
                "server", session, "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384", "TLSv1.2", "secp256r1");

        SSLSession unverifiedSession = mock(SSLSession.class);
        when(unverifiedSession.getPeerPrincipal()).thenThrow(new SSLPeerUnverifiedException("unverified"));
        assertThat(NonPostQuantumHandshake.getPeerPrincipalName(unverifiedSession))
                .isNull();
        assertThat(NonPostQuantumHandshake.getRequestedServerNames(unverifiedSession))
                .isEmpty();
    }

    private static byte[] tlsRecord(int contentType, byte[] payload) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(5 + payload.length);
        out.write(contentType);
        out.write(0x03);
        out.write(0x03);
        out.write((payload.length >>> 8) & 0xFF);
        out.write(payload.length & 0xFF);
        out.write(payload, 0, payload.length);
        return out.toByteArray();
    }

    private static byte[] handshakeMessage(int msgType, byte[] body) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(4 + body.length);
        out.write(msgType);
        out.write((body.length >>> 16) & 0xFF);
        out.write((body.length >>> 8) & 0xFF);
        out.write(body.length & 0xFF);
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static byte[] tls13ServerHello(int keyShareGroup, boolean includePsk) {
        ByteArrayOutputStream exts = new ByteArrayOutputStream();
        // supported_versions (0x002b) = TLS 1.3 (0x0304)
        writeUint16(exts, 0x002b);
        writeUint16(exts, 2);
        writeUint16(exts, 0x0304);

        if (keyShareGroup >= 0) {
            // key_share (0x0033): named_group(2) + key_exchange_len(2) + dummy key(4)
            writeUint16(exts, 0x0033);
            writeUint16(exts, 8);
            writeUint16(exts, keyShareGroup);
            writeUint16(exts, 4);
            exts.write(new byte[] {1, 2, 3, 4}, 0, 4);
        }
        if (includePsk) {
            writeUint16(exts, 0x0029);
            writeUint16(exts, 2);
            writeUint16(exts, 0);
        }
        return serverHelloBody(new byte[32], exts.toByteArray());
    }

    private static byte[] helloRetryRequest(int selectedGroup) {
        ByteArrayOutputStream exts = new ByteArrayOutputStream();
        writeUint16(exts, 0x002b);
        writeUint16(exts, 2);
        writeUint16(exts, 0x0304);
        writeUint16(exts, 0x0033);
        writeUint16(exts, 2);
        writeUint16(exts, selectedGroup);
        return serverHelloBody(HRR_RANDOM, exts.toByteArray());
    }

    private static byte[] tls12ServerHello() {
        return serverHelloBody(new byte[32], new byte[0]);
    }

    private static byte[] serverHelloBody(byte[] random, byte[] extensions) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeUint16(out, 0x0303);
        out.write(random, 0, 32);
        out.write(32); // session_id_len
        out.write(new byte[32], 0, 32);
        writeUint16(out, 0x1302); // cipher_suite
        out.write(0x00); // compression_method
        if (extensions.length > 0) {
            writeUint16(out, extensions.length);
            out.write(extensions, 0, extensions.length);
        }
        return out.toByteArray();
    }

    private static byte[] ecdheServerKeyExchange(int namedGroupId) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(0x03); // named_curve
        writeUint16(out, namedGroupId);
        out.write(32); // public key length
        out.write(new byte[32], 0, 32);
        return out.toByteArray();
    }

    private static void writeUint16(ByteArrayOutputStream out, int value) {
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            out.write(part, 0, part.length);
        }
        return out.toByteArray();
    }
}
