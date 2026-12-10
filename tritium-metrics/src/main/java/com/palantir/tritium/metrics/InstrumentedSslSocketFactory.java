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

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.Objects;
import javax.net.ssl.HandshakeCompletedListener;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.jspecify.annotations.Nullable;

final class InstrumentedSslSocketFactory extends SSLSocketFactory {

    private final SSLSocketFactory delegate;
    private final HandshakeCompletedListener listener;
    private final String name;

    InstrumentedSslSocketFactory(SSLSocketFactory delegate, TlsMetrics metrics, String name) {
        this.delegate = delegate;
        this.name = name;
        this.listener = newHandshakeListener(metrics, name);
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
    public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
        return wrap(delegate.createSocket(socket, host, port, autoClose));
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return wrap(delegate.createSocket(host, port));
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress inetAddress, int clientPort) throws IOException {
        return wrap(delegate.createSocket(host, port, inetAddress, clientPort));
    }

    @Override
    public Socket createSocket(InetAddress inetAddress, int port) throws IOException {
        return wrap(delegate.createSocket(inetAddress, port));
    }

    @Override
    public Socket createSocket(InetAddress inetAddress, int port, InetAddress clientAddress, int clientPort)
            throws IOException {
        return wrap(delegate.createSocket(inetAddress, port, clientAddress, clientPort));
    }

    @Override
    public Socket createSocket(Socket socket, InputStream consumed, boolean autoClose) throws IOException {
        return wrap(delegate.createSocket(socket, consumed, autoClose));
    }

    @Override
    public Socket createSocket() throws IOException {
        return wrap(delegate.createSocket());
    }

    @Override
    public String toString() {
        return "InstrumentedSSLSocketFactory{delegate=" + delegate + ", name=" + name + '}';
    }

    @Override
    public boolean equals(@Nullable Object other) {
        if (this == other) {
            return true;
        }
        if (other == null || getClass() != other.getClass()) {
            return false;
        }
        InstrumentedSslSocketFactory that = (InstrumentedSslSocketFactory) other;
        return delegate.equals(that.delegate) && name.equals(that.name);
    }

    @Override
    public int hashCode() {
        return Objects.hash(delegate, name);
    }

    private Socket wrap(Socket socket) {
        if (socket instanceof SSLSocket sslSocket && HandshakeInstrumentation.isSocketInstrumentationEnabled()) {
            sslSocket.addHandshakeCompletedListener(listener);
        }
        return socket;
    }

    static HandshakeCompletedListener newHandshakeListener(TlsMetrics metrics, String name) {
        // Uses ExtendedSSLSession.getNamedGroup() on JDK 28+; falls back to "unknown" on earlier JDKs because
        // SSLSocket does not expose raw handshake records.
        return event -> {
            SSLSession session = event.getSession();
            SSLSocket socket = event.getSocket();
            InetAddress peerAddress = socket != null ? socket.getInetAddress() : null;
            String peerHost = peerAddress != null ? peerAddress.getHostAddress() : null;
            int peerPort = socket != null ? socket.getPort() : -1;
            String cipherSuite = event.getCipherSuite();
            String protocol = session.getProtocol();
            String keyExchange = TlsHandshakeInspector.resolveFromSession(session, protocol, cipherSuite);
            HandshakeInstrumentation.record(
                    metrics, name, session, peerHost, peerPort, cipherSuite, protocol, keyExchange);
        };
    }
}
