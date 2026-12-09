/*
 * (c) Copyright 2019 Palantir Technologies Inc. All rights reserved.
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
import static org.assertj.core.api.Assumptions.assumeThat;

import com.codahale.metrics.Meter;
import com.google.common.collect.MoreCollectors;
import com.palantir.tritium.event.InstrumentationProperties;
import com.palantir.tritium.metrics.registry.DefaultTaggedMetricRegistry;
import com.palantir.tritium.metrics.registry.MetricName;
import com.palantir.tritium.metrics.registry.TaggedMetricRegistry;
import io.undertow.Undertow;
import io.undertow.UndertowOptions;
import io.undertow.protocols.ssl.SNIContextMatcher;
import io.undertow.protocols.ssl.SNISSLContext;
import io.undertow.server.handlers.ResponseCodeHandler;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Version;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.Objects;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLEngineResult.HandshakeStatus;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import org.awaitility.Awaitility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.xnio.Options;
import org.xnio.Sequence;
import uk.org.webcompere.systemstubs.jupiter.SystemStub;
import uk.org.webcompere.systemstubs.jupiter.SystemStubsExtension;
import uk.org.webcompere.systemstubs.properties.SystemProperties;

@ExtendWith(SystemStubsExtension.class)
final class InstrumentedSslContextTest {

    private static final String ENABLED_CIPHER = "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256";
    private static final String ENABLED_PROTOCOL = "TLSv1.2";
    private static final boolean IS_JAVA_8 = System.getProperty("java.version").startsWith("1.8");

    private static final int PORT = 4483;

    @SystemStub
    private SystemProperties systemProperties;

    @BeforeEach
    void beforeEach() {
        systemProperties.set("instrument.tls.socket", "true");
        InstrumentationProperties.reload();
    }

    @AfterEach
    void afterEach() {
        systemProperties.remove("instrument.tls.socket");
        InstrumentationProperties.reload();
    }

    @Test
    void testClientInstrumentationHttpsUrlConnection() throws Exception {
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        String contextName = "client-context";
        try (Closeable ignored = server(newServerContext())) {
            SSLContext context = MetricRegistries.instrument(metrics, newClientContext(), contextName);
            HttpsURLConnection con = (HttpsURLConnection) new URL("https://localhost:" + PORT).openConnection();
            con.setSSLSocketFactory(withNamedGroups(context.getSocketFactory(), "x25519"));
            assertThat(con.getResponseCode()).isEqualTo(200);
        }

        String expectedKeyExchange = TlsHandshakeInspector.hasSessionNamedGroupApi() ? "x25519" : "unknown";
        MetricName name = findName(
                metrics,
                MetricName.builder()
                        .safeName("tls.handshake")
                        .putSafeTags("context", contextName)
                        .putSafeTags("cipher", ENABLED_CIPHER)
                        .putSafeTags("protocol", ENABLED_PROTOCOL)
                        .putSafeTags("keyExchange", expectedKeyExchange)
                        .build());
        assertThat(metrics.getMetrics()).containsOnlyKeys(name);
        assertThat(metrics.meter(name).getCount()).isOne();
    }

    @Test
    void testClientInstrumentationJdkHttpClient() throws Exception {
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();

        String contextName = "jdk-client";
        SSLContext sslContext = MetricRegistries.instrument(metrics, newClientContext(), contextName);
        HttpClient client = HttpClient.newBuilder()
                .sslContext(sslContext)
                .version(Version.HTTP_1_1)
                .build();
        try (Closeable ignored = server(newServerContext())) {
            HttpRequest request = HttpRequest.newBuilder()
                    .GET()
                    .uri(URI.create("https://localhost:" + PORT))
                    .build();
            HttpResponse<String> response = client.send(request, BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.version()).isEqualTo(Version.HTTP_1_1);
        }

        MetricName name = findName(
                metrics,
                MetricName.builder()
                        .safeName("tls.handshake")
                        .putSafeTags("context", contextName)
                        .putSafeTags("cipher", ENABLED_CIPHER)
                        .putSafeTags("protocol", ENABLED_PROTOCOL)
                        .build());
        assertThat(name.safeTags().get("keyExchange")).isEqualTo("x25519");
        assertThat(metrics.getMetrics()).containsOnlyKeys(name);
        assertThat(metrics.meter(name).getCount()).isOne();
    }

    @Test
    void testClientInstrumentationOkHttp() throws Exception {
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        String contextName = "okhttp-client";
        SSLSocketFactory socketFactory =
                MetricRegistries.instrument(metrics, newClientContext().getSocketFactory(), contextName);
        OkHttpClient client = new OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .sslSocketFactory(socketFactory, newTrustManager())
                .protocols(Collections.singletonList(Protocol.HTTP_1_1))
                .build();
        try (Closeable ignored = server(newServerContext());
                Response response = client.newCall(new Request.Builder()
                                .url("https://localhost:" + PORT)
                                .get()
                                .build())
                        .execute()) {
            assertThat(response.code()).isEqualTo(200);
            assertThat(response.protocol()).isEqualTo(Protocol.HTTP_1_1);
        }

        MetricName name = findName(
                metrics,
                MetricName.builder()
                        .safeName("tls.handshake")
                        .putSafeTags("context", contextName)
                        .putSafeTags("cipher", ENABLED_CIPHER)
                        .putSafeTags("protocol", ENABLED_PROTOCOL)
                        .build());
        assertThat(metrics.getMetrics()).containsOnlyKeys(name);
        assertThat(metrics.meter(name).getCount()).isOne();
    }

    @Test
    void testClientInstrumentationOkHttpHttp2() throws Exception {
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        String contextName = "okhttp-client";
        SSLSocketFactory socketFactory =
                MetricRegistries.instrument(metrics, newClientContext().getSocketFactory(), contextName);
        OkHttpClient client = new OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .sslSocketFactory(socketFactory, newTrustManager())
                .build();
        try (Closeable ignored = server(newServerContext());
                Response response = client.newCall(new Request.Builder()
                                .url("https://localhost:" + PORT)
                                .get()
                                .build())
                        .execute()) {
            assertThat(response.code()).isEqualTo(200);
            // If http/2 does not work on java 9+ we have not properly implemented java 9 ALPN components properly
            assertThat(response.protocol()).isEqualTo(Protocol.HTTP_2);
        }

        MetricName name = findName(
                metrics,
                MetricName.builder()
                        .safeName("tls.handshake")
                        .putSafeTags("context", contextName)
                        .putSafeTags("cipher", ENABLED_CIPHER)
                        .putSafeTags("protocol", ENABLED_PROTOCOL)
                        .build());
        assertThat(metrics.getMetrics()).containsOnlyKeys(name);
        assertThat(metrics.meter(name).getCount()).isOne();
    }

    @Test
    void testServerInstrumentationHttp2() throws Exception {
        assumeThat(IS_JAVA_8)
                .describedAs("Java 8 does not support ALPN without additional help")
                .isFalse();
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        OkHttpClient client = new OkHttpClient.Builder()
                .retryOnConnectionFailure(false)
                .sslSocketFactory(newClientContext().getSocketFactory(), newTrustManager())
                .build();
        String contextName = "h2-server";
        try (Closeable ignored = server(MetricRegistries.instrument(metrics, newServerContext(), contextName));
                Response response = client.newCall(new Request.Builder()
                                .url("https://localhost:" + PORT)
                                .get()
                                .build())
                        .execute()) {
            assertThat(response.code()).isEqualTo(200);
            // If http/2 does not work on java 9+ we have not properly implemented java 9 ALPN components properly
            assertThat(response.protocol()).isEqualTo(Protocol.HTTP_2);
        }

        MetricName name = findName(
                metrics,
                MetricName.builder()
                        .safeName("tls.handshake")
                        .putSafeTags("context", contextName)
                        .putSafeTags("cipher", ENABLED_CIPHER)
                        .putSafeTags("protocol", ENABLED_PROTOCOL)
                        .build());
        assertThat(metrics.getMetrics()).containsOnlyKeys(name);
        assertThat(metrics.meter(name).getCount()).isOne();
    }

    @Test
    void testServerInstrumentation() throws Exception {
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        String contextName = "server-context";
        try (Closeable ignored = server(MetricRegistries.instrument(metrics, newServerContext(), contextName))) {
            HttpsURLConnection con = (HttpsURLConnection) new URL("https://localhost:" + PORT).openConnection();
            con.setSSLSocketFactory(newClientContext().getSocketFactory());
            assertThat(con.getResponseCode()).isEqualTo(200);
        }

        MetricName name = findName(
                metrics,
                MetricName.builder()
                        .safeName("tls.handshake")
                        .putSafeTags("context", contextName)
                        .putSafeTags("cipher", ENABLED_CIPHER)
                        .putSafeTags("protocol", ENABLED_PROTOCOL)
                        .build());
        assertThat(name.safeTags().get("keyExchange")).isEqualTo("x25519");
        assertThat(metrics.getMetrics()).containsOnlyKeys(name);
        assertThat(metrics.meter(name).getCount()).isOne();
    }

    @Test
    void testTls13KeyExchangeMetrics() throws Exception {
        TaggedMetricRegistry serverMetrics = new DefaultTaggedMetricRegistry();
        TaggedMetricRegistry clientMetrics = new DefaultTaggedMetricRegistry();
        String serverContext = "tls13-server";
        String clientContext = "tls13-jdk-client";
        try (Closeable ignored =
                tls13Server(MetricRegistries.instrument(serverMetrics, newTlsServerContext(), serverContext))) {
            for (String group : new String[] {"X25519MLKEM768", "secp256r1"}) {
                handshake(newTlsClientContext(), "TLSv1.3", new String[] {group});
                Awaitility.waitAtMost(Duration.ofSeconds(3)).untilAsserted(() -> {
                    MetricName name = findName(
                            serverMetrics,
                            MetricName.builder()
                                    .safeName("tls.handshake")
                                    .putSafeTags("context", serverContext)
                                    .putSafeTags("protocol", "TLSv1.3")
                                    .putSafeTags("keyExchange", group)
                                    .build());
                    assertThat(serverMetrics.meter(name).getCount()).isOne();
                });
            }

            // Trigger a real TLS 1.3 HelloRetryRequest: SecP256r1MLKEM768 is not enabled on the server by default,
            // so the server emits HRR + middlebox ChangeCipherSpec before completing with X25519MLKEM768.
            handshake(newTlsClientContext(), "TLSv1.3", new String[] {"SecP256r1MLKEM768", "X25519MLKEM768"});
            Awaitility.waitAtMost(Duration.ofSeconds(3)).untilAsserted(() -> {
                MetricName pqName = findName(
                        serverMetrics,
                        MetricName.builder()
                                .safeName("tls.handshake")
                                .putSafeTags("context", serverContext)
                                .putSafeTags("protocol", "TLSv1.3")
                                .putSafeTags("keyExchange", "X25519MLKEM768")
                                .build());
                assertThat(serverMetrics.meter(pqName).getCount()).isEqualTo(2);
            });

            // Exercise client-mode SSLEngine#unwrap with JDK HttpClient.
            SSLParameters params = new SSLParameters();
            params.setProtocols(new String[] {"TLSv1.3"});
            HttpClient client = HttpClient.newBuilder()
                    .sslContext(MetricRegistries.instrument(clientMetrics, newTlsClientContext(), clientContext))
                    .sslParameters(params)
                    .version(Version.HTTP_1_1)
                    .build();
            HttpResponse<String> response = client.send(
                    HttpRequest.newBuilder()
                            .GET()
                            .uri(URI.create("https://localhost:" + PORT))
                            .build(),
                    BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertThat(response.statusCode()).isEqualTo(200);
            MetricName clientName = findName(
                    clientMetrics,
                    MetricName.builder()
                            .safeName("tls.handshake")
                            .putSafeTags("context", clientContext)
                            .putSafeTags("protocol", "TLSv1.3")
                            .putSafeTags("keyExchange", "X25519MLKEM768")
                            .build());
            assertThat(clientMetrics.meter(clientName).getCount()).isOne();
        }
    }

    @Test
    void testServerTls12ResumedSessionKeyExchange() throws Exception {
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        String contextName = "tls12-resumed-server";
        try (Closeable ignored = server(MetricRegistries.instrument(metrics, newServerContext(), contextName))) {
            SSLContext sharedClientContext = newClientContext();
            handshake(sharedClientContext, "TLSv1.2", new String[] {"secp256r1"});
            handshake(sharedClientContext, "TLSv1.2", new String[] {"secp256r1"});
            Awaitility.waitAtMost(Duration.ofSeconds(3)).untilAsserted(() -> {
                MetricName initial = findName(
                        metrics,
                        MetricName.builder()
                                .safeName("tls.handshake")
                                .putSafeTags("context", contextName)
                                .putSafeTags("cipher", ENABLED_CIPHER)
                                .putSafeTags("protocol", ENABLED_PROTOCOL)
                                .putSafeTags("keyExchange", "secp256r1")
                                .build());
                MetricName resumed = findName(
                        metrics,
                        MetricName.builder()
                                .safeName("tls.handshake")
                                .putSafeTags("context", contextName)
                                .putSafeTags("cipher", ENABLED_CIPHER)
                                .putSafeTags("protocol", ENABLED_PROTOCOL)
                                .putSafeTags("keyExchange", "resumed")
                                .build());
                assertThat(metrics.meter(initial).getCount()).isOne();
                assertThat(metrics.meter(resumed).getCount()).isOne();
            });
        }
    }

    @Test
    void testServerSslEngineBeginHandshakeDuringInitialHandshakeKeepsKeyExchange() throws Exception {
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        String contextName = "engine-server";
        SSLEngine server = MetricRegistries.instrument(metrics, newTlsServerContext(), contextName)
                .createSSLEngine();
        server.setUseClientMode(false);
        SSLEngine client = newTlsClientContext().createSSLEngine();
        client.setUseClientMode(true);
        SSLParameters params = client.getSSLParameters();
        params.setProtocols(new String[] {"TLSv1.3"});
        setNamedGroups(params, new String[] {"x25519"});
        client.setSSLParameters(params);

        ByteBuffer clientToServer = ByteBuffer.allocate(64 * 1024);
        ByteBuffer serverToClient = ByteBuffer.allocate(64 * 1024);
        client.beginHandshake();
        wrapAll(client, clientToServer); // ClientHello
        unwrapAll(server, clientToServer);
        wrapAll(server, serverToClient); // ServerHello through the server Finished
        // The handshake is still in progress, so this must not discard the key exchange read from the ServerHello.
        server.beginHandshake();
        completeHandshake(client, server, clientToServer, serverToClient);

        MetricName name = findName(
                metrics,
                MetricName.builder()
                        .safeName("tls.handshake")
                        .putSafeTags("context", contextName)
                        .putSafeTags("protocol", "TLSv1.3")
                        .putSafeTags("keyExchange", "x25519")
                        .build());
        assertThat(metrics.meter(name).getCount()).isOne();
    }

    @Test
    void testServerSslEngineTls13KeyUpdateIsNotCountedAsHandshake() throws Exception {
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        String contextName = "engine-key-update";
        SSLEngine server = MetricRegistries.instrument(metrics, newTlsServerContext(), contextName)
                .createSSLEngine();
        server.setUseClientMode(false);
        SSLEngine client = newTlsClientContext().createSSLEngine();
        client.setUseClientMode(true);
        SSLParameters params = client.getSSLParameters();
        params.setProtocols(new String[] {"TLSv1.3"});
        setNamedGroups(params, new String[] {"x25519"});
        client.setSSLParameters(params);

        ByteBuffer clientToServer = ByteBuffer.allocate(64 * 1024);
        ByteBuffer serverToClient = ByteBuffer.allocate(64 * 1024);
        client.beginHandshake();
        completeHandshake(client, server, clientToServer, serverToClient);
        // On an established TLS 1.3 session this sends a KeyUpdate rather than starting a new handshake.
        server.beginHandshake();
        completeHandshake(client, server, clientToServer, serverToClient);

        assertThat(handshakeCount(metrics, contextName, null)).isOne();
    }

    @Test
    void testServerSslEngineRenegotiationDoesNotReuseInitialKeyExchange() throws Exception {
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        String contextName = "engine-renegotiation";
        SSLEngine server = MetricRegistries.instrument(metrics, newTlsServerContext(), contextName)
                .createSSLEngine();
        server.setUseClientMode(false);
        SSLEngine client = newTlsClientContext().createSSLEngine();
        client.setUseClientMode(true);
        SSLParameters params = client.getSSLParameters();
        params.setProtocols(new String[] {"TLSv1.2"});
        setNamedGroups(params, new String[] {"x25519"});
        client.setSSLParameters(params);

        ByteBuffer clientToServer = ByteBuffer.allocate(64 * 1024);
        ByteBuffer serverToClient = ByteBuffer.allocate(64 * 1024);
        client.beginHandshake();
        completeHandshake(client, server, clientToServer, serverToClient);
        // Renegotiate with a different group so a stale key exchange from the first handshake can't pass. The second
        // handshake's records are encrypted, so before JDK 28 it is unknown; with getNamedGroup() it is read from the
        // session.
        SSLParameters renegotiationParams = client.getSSLParameters();
        setNamedGroups(renegotiationParams, new String[] {"secp256r1"});
        client.setSSLParameters(renegotiationParams);
        server.beginHandshake();
        completeHandshake(client, server, clientToServer, serverToClient);

        boolean hasSessionApi = TlsHandshakeInspector.sessionGetNamedGroupHandle() != null;
        assertThat(handshakeCount(metrics, contextName, "x25519")).isOne();
        assertThat(handshakeCount(metrics, contextName, hasSessionApi ? "secp256r1" : "unknown"))
                .isOne();
    }

    @Test
    void testInstrumentedSniEngineBeginHandshakeBeforeClientHello() throws Exception {
        // Undertow's SNI engine has no session until it has read the ClientHello.
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        String contextName = "engine-sni";
        SSLContext sniContext = new SNISSLContext(new SNIContextMatcher.Builder()
                .setDefaultContext(newTlsServerContext())
                .build());
        SSLEngine server =
                MetricRegistries.instrument(metrics, sniContext, contextName).createSSLEngine();
        server.setUseClientMode(false);
        SSLEngine client = newTlsClientContext().createSSLEngine("localhost", PORT);
        client.setUseClientMode(true);

        ByteBuffer clientToServer = ByteBuffer.allocate(64 * 1024);
        ByteBuffer serverToClient = ByteBuffer.allocate(64 * 1024);
        server.beginHandshake();
        client.beginHandshake();
        completeHandshake(client, server, clientToServer, serverToClient);

        assertThat(handshakeCount(metrics, contextName, null)).isOne();
    }

    /** Sums {@code tls.handshake} for a context, optionally restricted to one key exchange. */
    private static long handshakeCount(TaggedMetricRegistry metrics, String contextName, @Nullable String keyExchange) {
        return metrics.getMetrics().entrySet().stream()
                .filter(entry -> entry.getKey().safeName().equals("tls.handshake")
                        && contextName.equals(entry.getKey().safeTags().get("context"))
                        && (keyExchange == null
                                || keyExchange.equals(entry.getKey().safeTags().get("keyExchange"))))
                .mapToLong(entry -> ((Meter) entry.getValue()).getCount())
                .sum();
    }

    @Test
    void testSslEngineUnwrapNotInstrumented() throws IOException, GeneralSecurityException {
        SSLEngine engine = newServerContext().createSSLEngine();
        assertThat(MetricRegistries.unwrap(engine)).isSameAs(engine);
    }

    @Test
    void testSslEngineUnwrapInstrumentedTwice() throws IOException, GeneralSecurityException {
        SSLContext context = newServerContext();
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        SSLContext wrapped =
                MetricRegistries.instrument(metrics, MetricRegistries.instrument(metrics, context, "first"), "second");
        SSLEngine engine = wrapped.createSSLEngine();
        assertThat(engine).isInstanceOf(InstrumentedSslEngine.class);
        assertThat(MetricRegistries.unwrap(engine)).isNotNull().isNotInstanceOf(InstrumentedSslEngine.class);
    }

    @Test
    void testSslContext_equality() throws IOException, GeneralSecurityException {
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        SSLContext context = newClientContext();
        SSLContext instrumentedFirst = MetricRegistries.instrument(metrics, context, "factory");
        SSLContext instrumentedSecond = MetricRegistries.instrument(metrics, context, "factory");
        SSLContext instrumentedThirdDifferentName = MetricRegistries.instrument(metrics, context, "other");
        assertThat(instrumentedFirst).isEqualTo(instrumentedSecond).isNotEqualTo(instrumentedThirdDifferentName);
        assertThat(instrumentedFirst).hasSameHashCodeAs(instrumentedSecond);
        assertThat(instrumentedFirst.hashCode()).isNotEqualTo(instrumentedThirdDifferentName.hashCode());
    }

    @Test
    void testSslSocketFactory_equality() throws IOException, GeneralSecurityException {
        TaggedMetricRegistry metrics = new DefaultTaggedMetricRegistry();
        SSLSocketFactory socketFactory = newClientContext().getSocketFactory();
        SSLSocketFactory instrumentedFirst = MetricRegistries.instrument(metrics, socketFactory, "factory");
        SSLSocketFactory instrumentedSecond = MetricRegistries.instrument(metrics, socketFactory, "factory");
        SSLSocketFactory instrumentedThirdDifferentName = MetricRegistries.instrument(metrics, socketFactory, "other");
        assertThat(instrumentedFirst).isEqualTo(instrumentedSecond).isNotEqualTo(instrumentedThirdDifferentName);
        assertThat(instrumentedFirst).hasSameHashCodeAs(instrumentedSecond);
        assertThat(instrumentedFirst.hashCode()).isNotEqualTo(instrumentedThirdDifferentName.hashCode());
    }

    private static Closeable server(SSLContext context) {
        Undertow server = Undertow.builder()
                .addHttpsListener(PORT, "0.0.0.0", context)
                .setWorkerThreads(1)
                .setIoThreads(1)
                .setServerOption(UndertowOptions.ENABLE_HTTP2, true)
                .setServerOption(UndertowOptions.SHUTDOWN_TIMEOUT, 1000)
                .setSocketOption(Options.SSL_ENABLED_CIPHER_SUITES, Sequence.of(ENABLED_CIPHER))
                .setSocketOption(Options.SSL_ENABLED_PROTOCOLS, Sequence.of(ENABLED_PROTOCOL))
                .setHandler(ResponseCodeHandler.HANDLE_200) // Always responds 200
                .build();
        server.start();
        return server::stop;
    }

    private static Closeable tls13Server(SSLContext context) {
        Undertow server = Undertow.builder()
                .addHttpsListener(PORT, "0.0.0.0", context)
                .setWorkerThreads(1)
                .setIoThreads(1)
                .setServerOption(UndertowOptions.ENABLE_HTTP2, true)
                .setServerOption(UndertowOptions.SHUTDOWN_TIMEOUT, 1000)
                .setSocketOption(Options.SSL_ENABLED_PROTOCOLS, Sequence.of("TLSv1.3"))
                .setHandler(ResponseCodeHandler.HANDLE_200)
                .build();
        server.start();
        return server::stop;
    }

    private static void handshake(SSLContext sslContext, String protocol, @Nullable String[] namedGroups)
            throws Exception {
        try (SSLSocket socket = (SSLSocket) sslContext.getSocketFactory().createSocket("localhost", PORT)) {
            SSLParameters params = socket.getSSLParameters();
            params.setProtocols(new String[] {protocol});
            if (namedGroups != null) {
                setNamedGroups(params, namedGroups);
            }
            socket.setSSLParameters(params);
            socket.startHandshake();
            assertThat(socket.getSession().getProtocol()).isEqualTo(protocol);
        }
    }

    /** Shuttles handshake records between two in-memory engines until neither has anything left to send. */
    private static void completeHandshake(
            SSLEngine client, SSLEngine server, ByteBuffer clientToServer, ByteBuffer serverToClient)
            throws SSLException {
        for (int round = 0; round < 10; round++) {
            unwrapAll(client, serverToClient);
            wrapAll(client, clientToServer);
            unwrapAll(server, clientToServer);
            wrapAll(server, serverToClient);
            if (client.getHandshakeStatus() == HandshakeStatus.NOT_HANDSHAKING
                    && server.getHandshakeStatus() == HandshakeStatus.NOT_HANDSHAKING
                    && clientToServer.position() == 0
                    && serverToClient.position() == 0) {
                return;
            }
        }
        throw new AssertionError("Handshake did not complete");
    }

    private static void wrapAll(SSLEngine engine, ByteBuffer network) throws SSLException {
        while (engine.getHandshakeStatus() == HandshakeStatus.NEED_WRAP) {
            SSLEngineResult result = engine.wrap(ByteBuffer.allocate(0), network);
            assertThat(result.getStatus()).as("wrap %s", result).isEqualTo(SSLEngineResult.Status.OK);
            runDelegatedTasks(engine);
        }
    }

    private static void unwrapAll(SSLEngine engine, ByteBuffer network) throws SSLException {
        network.flip();
        ByteBuffer application = ByteBuffer.allocate(64 * 1024);
        while (network.hasRemaining() && engine.getHandshakeStatus() != HandshakeStatus.NEED_WRAP) {
            SSLEngineResult result = engine.unwrap(network, application);
            runDelegatedTasks(engine);
            if (result.bytesConsumed() == 0) {
                break;
            }
        }
        network.compact();
    }

    private static void runDelegatedTasks(SSLEngine engine) {
        Runnable task;
        while ((task = engine.getDelegatedTask()) != null) {
            task.run();
        }
    }

    private static void setNamedGroups(SSLParameters params, String[] namedGroups) throws Exception {
        // Use reflection because tritium-metrics compiles with libraryTarget=17 while runtime is JDK 25
        Method setNamedGroups = SSLParameters.class.getMethod("setNamedGroups", String[].class);
        setNamedGroups.invoke(params, (Object) namedGroups);
    }

    private static SSLSocketFactory withNamedGroups(SSLSocketFactory delegate, String... namedGroups) {
        return new SSLSocketFactory() {
            private Socket configure(Socket socket) {
                if (socket instanceof SSLSocket sslSocket) {
                    SSLParameters params = sslSocket.getSSLParameters();
                    try {
                        setNamedGroups(params, namedGroups);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                    sslSocket.setSSLParameters(params);
                }
                return socket;
            }

            @Override
            public String[] getDefaultCipherSuites() {
                return delegate.getDefaultCipherSuites();
            }

            @Override
            public String[] getSupportedCipherSuites() {
                return delegate.getSupportedCipherSuites();
            }

            @Override
            public Socket createSocket() throws IOException {
                return configure(delegate.createSocket());
            }

            @Override
            public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
                return configure(delegate.createSocket(socket, host, port, autoClose));
            }

            @Override
            public Socket createSocket(String host, int port) throws IOException {
                return configure(delegate.createSocket(host, port));
            }

            @Override
            public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
                return configure(delegate.createSocket(host, port, localHost, localPort));
            }

            @Override
            public Socket createSocket(InetAddress host, int port) throws IOException {
                return configure(delegate.createSocket(host, port));
            }

            @Override
            public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort)
                    throws IOException {
                return configure(delegate.createSocket(address, port, localAddress, localPort));
            }
        };
    }

    private static SSLContext newClientContext() throws IOException, GeneralSecurityException {
        return newSslContext("client_keystore.jks", "clientStore", ENABLED_PROTOCOL);
    }

    private static SSLContext newServerContext() throws IOException, GeneralSecurityException {
        return newSslContext("server_keystore.jks", "serverStore", ENABLED_PROTOCOL);
    }

    private static SSLContext newTlsClientContext() throws IOException, GeneralSecurityException {
        return newSslContext("client_keystore.jks", "clientStore", "TLS");
    }

    private static SSLContext newTlsServerContext() throws IOException, GeneralSecurityException {
        return newSslContext("server_keystore.jks", "serverStore", "TLS");
    }

    private static SSLContext newSslContext(String name, String pass, String protocol)
            throws IOException, GeneralSecurityException {
        KeyStore keystore = loadKeystore(name, pass);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keystore, pass.toCharArray());

        SSLContext context = SSLContext.getInstance(protocol);
        context.init(kmf.getKeyManagers(), new TrustManager[] {newTrustManager()}, null);
        return context;
    }

    private static X509TrustManager newTrustManager() throws IOException, GeneralSecurityException {
        KeyStore truststore = loadKeystore("truststore.jks", "caStore");
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(truststore);
        return Arrays.stream(tmf.getTrustManagers())
                .filter(trustManager -> trustManager instanceof X509TrustManager)
                .map(trustManager -> (X509TrustManager) trustManager)
                .findFirst()
                .orElseThrow(AssertionError::new);
    }

    private static KeyStore loadKeystore(String name, String password) throws IOException, GeneralSecurityException {
        KeyStore keyStore = KeyStore.getInstance("JKS");
        try (InputStream stream = InstrumentedSslContextTest.class
                .getClassLoader()
                .getResource(name)
                .openStream()) {
            keyStore.load(stream, password.toCharArray());
        }
        return keyStore;
    }

    @SuppressWarnings("JdkObsolete")
    private static MetricName findName(TaggedMetricRegistry metrics, MetricName baseName) {
        return metrics.getMetrics().keySet().stream()
                .filter(name -> Objects.equals(name.safeName(), baseName.safeName())
                        && name.safeTags()
                                .entrySet()
                                .containsAll(baseName.safeTags().entrySet()))
                .collect(MoreCollectors.toOptional())
                .orElseThrow(() -> new AssertionError("Expected metric matching " + baseName + " but found "
                        + metrics.getMetrics().keySet()));
    }
}
