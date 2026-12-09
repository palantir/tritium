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

import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import org.jspecify.annotations.Nullable;

final class InstrumentedSslEngine extends SSLEngine {

    private static final SafeLogger log = SafeLoggerFactory.get(InstrumentedSslEngine.class);
    private static final int MAX_UNWRAP_SNAPSHOT_BYTES = 64 * 1024;

    // Handshake counting states. A FINISHED result is only counted in HANDSHAKING. 'beginHandshake' moves IDLE back to
    // HANDSHAKING for TLS 1.2 renegotiation. TLS 1.3 sessions settle in KEY_UPDATES_ONLY because 'beginHandshake' on an
    // established TLS 1.3 session only sends a KeyUpdate, which rotates traffic keys without a new handshake.
    private static final int HANDSHAKING = 0;
    private static final int IDLE = 1;
    private static final int KEY_UPDATES_ONLY = 2;

    enum SessionApiSupport {
        UNKNOWN,
        SUPPORTED,
        UNSUPPORTED
    }

    private static final ClassValue<AtomicReference<SessionApiSupport>> ENGINE_SESSION_API_SUPPORT =
            new ClassValue<>() {
                @Override
                protected AtomicReference<SessionApiSupport> computeValue(Class<?> _type) {
                    return new AtomicReference<>(SessionApiSupport.UNKNOWN);
                }
            };

    private final AtomicInteger handshakeState = new AtomicInteger(HANDSHAKING);
    private final @Nullable MethodHandle getNamedGroupHandle;
    private final AtomicReference<SessionApiSupport> sessionApiSupport;
    // False once this SSLEngine provider class is confirmed to implement ExtendedSSLSession.getNamedGroup(). Checked
    // before the volatile inspector so engines that never inspect skip the volatile read on every wrap and unwrap.
    private final boolean inspectionEnabled;
    // Only non-null until the initial handshake finishes or inspection gives up, so later handshakes (such as TLS 1.2
    // renegotiation, whose records are encrypted) resolve through the session API and the inspector is not retained
    // for the lifetime of the connection.
    private volatile @Nullable TlsHandshakeInspector inspector;
    private final SSLEngine engine;
    private final TlsMetrics metrics;
    private final String name;

    /**
     * Instrument the provided {@link SSLEngine}.
     * Note that this assumes up-to-date JVMs, older Java 8 releases did not provide
     * ALPN API methods {@link #getApplicationProtocol()}, {@link #getHandshakeApplicationProtocol()},
     * {@link #setHandshakeApplicationProtocolSelector(BiFunction)}, {@link #getHandshakeApplicationProtocolSelector()}.
     * Using this method on an older jre8 release will not fail outright, but some callers may assume
     * ALPN is supported by this implementation when calls to the delegate fail. Reflection is not
     * used here because it increases risk of incorrect behavior using graalvm native-images.
     *
     * @see <a href="https://openjdk.java.net/jeps/244">JEP 244</a>
     * @see <a href="https://bugs.openjdk.java.net/browse/JDK-8230977">JDK-8230977</a>
     */
    static SSLEngine instrument(SSLEngine engine, TlsMetrics metrics, String name) {
        return new InstrumentedSslEngine(engine, metrics, name);
    }

    // Extracts a delegate SSLEngine instance if the input is wrapped.
    static SSLEngine extractDelegate(SSLEngine maybeInstrumented) {
        SSLEngine current = maybeInstrumented;
        while (current instanceof InstrumentedSslEngine engine) {
            current = engine.engine;
        }
        return current;
    }

    private InstrumentedSslEngine(SSLEngine engine, TlsMetrics metrics, String name) {
        this(
                engine,
                metrics,
                name,
                TlsHandshakeInspector.sessionGetNamedGroupHandle(),
                ENGINE_SESSION_API_SUPPORT.get(extractDelegate(engine).getClass()));
    }

    InstrumentedSslEngine(
            SSLEngine engine,
            TlsMetrics metrics,
            String name,
            @Nullable MethodHandle getNamedGroupHandle,
            AtomicReference<SessionApiSupport> sessionApiSupport) {
        this.engine = engine;
        this.metrics = metrics;
        this.name = name;
        this.getNamedGroupHandle = getNamedGroupHandle;
        this.sessionApiSupport = sessionApiSupport;
        this.inspectionEnabled = getNamedGroupHandle == null || sessionApiSupport.get() != SessionApiSupport.SUPPORTED;
        this.inspector = inspectionEnabled ? new TlsHandshakeInspector() : null;
    }

    @Override
    public String getPeerHost() {
        return engine.getPeerHost();
    }

    @Override
    public int getPeerPort() {
        return engine.getPeerPort();
    }

    @Override
    public SSLEngineResult wrap(ByteBuffer src, ByteBuffer dst) throws SSLException {
        TlsHandshakeInspector current = activeInspector(/* clientMode= */ false);
        int dstStart = current != null ? dst.position() : 0;
        SSLEngineResult result = engine.wrap(src, dst);
        if (current != null && result.bytesProduced() > 0) {
            inspectSafely(current, dst, dstStart, dstStart + result.bytesProduced());
        }
        return check(result);
    }

    @Override
    public SSLEngineResult wrap(ByteBuffer[] sources, ByteBuffer byteBuffer) throws SSLException {
        TlsHandshakeInspector current = activeInspector(/* clientMode= */ false);
        int dstStart = current != null ? byteBuffer.position() : 0;
        SSLEngineResult result = engine.wrap(sources, byteBuffer);
        if (current != null && result.bytesProduced() > 0) {
            inspectSafely(current, byteBuffer, dstStart, dstStart + result.bytesProduced());
        }
        return check(result);
    }

    @Override
    public SSLEngineResult wrap(ByteBuffer[] sources, int offset, int length, ByteBuffer dest) throws SSLException {
        TlsHandshakeInspector current = activeInspector(/* clientMode= */ false);
        int dstStart = current != null ? dest.position() : 0;
        SSLEngineResult result = engine.wrap(sources, offset, length, dest);
        if (current != null && result.bytesProduced() > 0) {
            inspectSafely(current, dest, dstStart, dstStart + result.bytesProduced());
        }
        return check(result);
    }

    @Override
    public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer dst) throws SSLException {
        TlsHandshakeInspector current = activeInspector(/* clientMode= */ true);
        byte[] snapshot = current != null ? snapshotClientInput(src) : null;
        SSLEngineResult result = engine.unwrap(src, dst);
        if (current != null) {
            inspectClientInput(current, snapshot, result.bytesConsumed());
        }
        return check(result);
    }

    @Override
    public SSLEngineResult unwrap(ByteBuffer byteBuffer, ByteBuffer[] byteBuffers) throws SSLException {
        TlsHandshakeInspector current = activeInspector(/* clientMode= */ true);
        byte[] snapshot = current != null ? snapshotClientInput(byteBuffer) : null;
        SSLEngineResult result = engine.unwrap(byteBuffer, byteBuffers);
        if (current != null) {
            inspectClientInput(current, snapshot, result.bytesConsumed());
        }
        return check(result);
    }

    @Override
    public SSLEngineResult unwrap(ByteBuffer src, ByteBuffer[] dsts, int offset, int length) throws SSLException {
        TlsHandshakeInspector current = activeInspector(/* clientMode= */ true);
        byte[] snapshot = current != null ? snapshotClientInput(src) : null;
        SSLEngineResult result = engine.unwrap(src, dsts, offset, length);
        if (current != null) {
            inspectClientInput(current, snapshot, result.bytesConsumed());
        }
        return check(result);
    }

    @Override
    public Runnable getDelegatedTask() {
        return engine.getDelegatedTask();
    }

    @Override
    public void closeInbound() throws SSLException {
        engine.closeInbound();
    }

    @Override
    public boolean isInboundDone() {
        return engine.isInboundDone();
    }

    @Override
    public void closeOutbound() {
        engine.closeOutbound();
    }

    @Override
    public boolean isOutboundDone() {
        return engine.isOutboundDone();
    }

    @Override
    public String[] getSupportedCipherSuites() {
        return engine.getSupportedCipherSuites();
    }

    @Override
    public String[] getEnabledCipherSuites() {
        return engine.getEnabledCipherSuites();
    }

    @Override
    public void setEnabledCipherSuites(String[] strings) {
        engine.setEnabledCipherSuites(strings);
    }

    @Override
    public String[] getSupportedProtocols() {
        return engine.getSupportedProtocols();
    }

    @Override
    public String[] getEnabledProtocols() {
        return engine.getEnabledProtocols();
    }

    @Override
    public void setEnabledProtocols(String[] strings) {
        engine.setEnabledProtocols(strings);
    }

    @Override
    public SSLSession getSession() {
        return engine.getSession();
    }

    @Override
    public SSLSession getHandshakeSession() {
        return engine.getHandshakeSession();
    }

    @Override
    public void beginHandshake() throws SSLException {
        engine.beginHandshake();
        handshakeState.compareAndSet(/* expectedValue= */ IDLE, /* newValue= */ HANDSHAKING);
    }

    @Override
    public SSLEngineResult.HandshakeStatus getHandshakeStatus() {
        return engine.getHandshakeStatus();
    }

    @Override
    public void setUseClientMode(boolean mode) {
        engine.setUseClientMode(mode);
    }

    @Override
    public boolean getUseClientMode() {
        return engine.getUseClientMode();
    }

    @Override
    public void setNeedClientAuth(boolean need) {
        engine.setNeedClientAuth(need);
    }

    @Override
    public boolean getNeedClientAuth() {
        return engine.getNeedClientAuth();
    }

    @Override
    public void setWantClientAuth(boolean want) {
        engine.setWantClientAuth(want);
    }

    @Override
    public boolean getWantClientAuth() {
        return engine.getWantClientAuth();
    }

    @Override
    public void setEnableSessionCreation(boolean flag) {
        engine.setEnableSessionCreation(flag);
    }

    @Override
    public boolean getEnableSessionCreation() {
        return engine.getEnableSessionCreation();
    }

    @Override
    public SSLParameters getSSLParameters() {
        return engine.getSSLParameters();
    }

    @Override
    public void setSSLParameters(SSLParameters sslParameters) {
        engine.setSSLParameters(sslParameters);
    }

    @Override
    public String toString() {
        return getClass().getSimpleName() + "{name=" + name + ", delegate=" + engine + '}';
    }

    @Override
    public String getApplicationProtocol() {
        return engine.getApplicationProtocol();
    }

    @Override
    public String getHandshakeApplicationProtocol() {
        return engine.getHandshakeApplicationProtocol();
    }

    @Override
    public void setHandshakeApplicationProtocolSelector(BiFunction<SSLEngine, List<String>, String> selector) {
        engine.setHandshakeApplicationProtocolSelector(selector);
    }

    @Override
    @SuppressWarnings("NoFunctionalReturnType")
    public BiFunction<SSLEngine, List<String>, String> getHandshakeApplicationProtocolSelector() {
        return engine.getHandshakeApplicationProtocolSelector();
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (this == other) {
            return true;
        }
        if (other instanceof InstrumentedSslEngine that) {
            return engine.equals(that.engine) && name.equals(that.name);
        }
        return false;
    }

    @Override
    public int hashCode() {
        return Objects.hash(engine, name);
    }

    /**
     * Returns the inspector if it should see this engine's traffic: server-mode {@code wrap} output or client-mode
     * {@code unwrap} input, while the initial handshake is still in progress.
     */
    private @Nullable TlsHandshakeInspector activeInspector(boolean clientMode) {
        if (!inspectionEnabled) {
            return null;
        }
        TlsHandshakeInspector current = inspector;
        if (current == null || current.isDone() || engine.getUseClientMode() != clientMode) {
            return null;
        }
        return current;
    }

    private static byte @Nullable [] snapshotClientInput(@Nullable ByteBuffer src) {
        if (src == null || !src.hasRemaining()) {
            return null;
        }
        int len = Math.min(src.remaining(), MAX_UNWRAP_SNAPSHOT_BYTES);
        byte[] snapshot = new byte[len];
        src.get(src.position(), snapshot, 0, len);
        return snapshot;
    }

    private void inspectClientInput(TlsHandshakeInspector current, byte @Nullable [] snapshot, int bytesConsumed) {
        if (snapshot == null || bytesConsumed <= 0) {
            return;
        }
        if (bytesConsumed > snapshot.length) {
            // Consumed input the snapshot did not capture, so the key exchange cannot be read reliably.
            inspector = null;
            return;
        }
        inspectSafely(current, ByteBuffer.wrap(snapshot), 0, bytesConsumed);
    }

    private static void inspectSafely(TlsHandshakeInspector current, ByteBuffer buffer, int startPos, int endPos) {
        try {
            current.inspectServerFlight(buffer, startPos, endPos);
        } catch (RuntimeException e) {
            log.debug("Failed to inspect TLS handshake key exchange", e);
        }
    }

    private String resolveKeyExchange(
            SSLSession session, String protocol, String cipherSuite, @Nullable TlsHandshakeInspector current) {
        if (getNamedGroupHandle != null && sessionApiSupport.get() != SessionApiSupport.UNSUPPORTED) {
            String fromSession =
                    TlsHandshakeInspector.tryResolveFromSession(session, protocol, cipherSuite, getNamedGroupHandle);
            if (fromSession != null) {
                sessionApiSupport.compareAndSet(SessionApiSupport.UNKNOWN, SessionApiSupport.SUPPORTED);
                return fromSession;
            }
            sessionApiSupport.set(SessionApiSupport.UNSUPPORTED);
        }
        return current != null ? current.resolveKeyExchange(cipherSuite) : TlsHandshakeInspector.KEY_EXCHANGE_UNKNOWN;
    }

    private SSLEngineResult check(SSLEngineResult result) {
        if (result.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.FINISHED
                && handshakeState.get() == HANDSHAKING) {
            try {
                recordHandshake();
            } catch (RuntimeException e) {
                log.warn("Failed to record handshake metrics", e);
            }
        }
        return result;
    }

    private void recordHandshake() {
        SSLSession session = engine.getSession();
        String protocol = session != null ? session.getProtocol() : null;
        // The next state is chosen before claiming this FINISHED so a concurrent 'beginHandshake' cannot re-arm
        // counting between the claim and the TLS 1.3 check.
        int next = isTls13(protocol) ? KEY_UPDATES_ONLY : IDLE;
        if (!handshakeState.compareAndSet(/* expectedValue= */ HANDSHAKING, /* newValue= */ next)) {
            return;
        }
        TlsHandshakeInspector current = inspector;
        if (current != null) {
            inspector = null;
        }
        if (session != null && protocol != null) {
            String cipherSuite = session.getCipherSuite();
            String keyExchange = resolveKeyExchange(session, protocol, cipherSuite, current);
            HandshakeInstrumentation.record(metrics, name, session, cipherSuite, protocol, keyExchange);
        }
    }

    private static boolean isTls13(@Nullable String protocol) {
        return "TLSv1.3".equals(protocol) || "DTLSv1.3".equals(protocol);
    }
}
