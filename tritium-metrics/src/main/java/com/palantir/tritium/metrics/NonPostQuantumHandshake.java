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

import com.palantir.logsafe.SafeArg;
import com.palantir.logsafe.UnsafeArg;
import com.palantir.logsafe.logger.SafeLogger;
import com.palantir.logsafe.logger.SafeLoggerFactory;
import java.security.Principal;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.ExtendedSSLSession;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import org.jspecify.annotations.Nullable;

/**
 * Dedicated debug logger for TLS handshakes that do not negotiate TLS 1.3 with a post-quantum or hybrid post-quantum
 * key exchange. Separate from {@link HandshakeInstrumentation} so operators can enable debug logging exclusively for
 * classical or non-TLS-1.3 handshakes without logging every healthy handshake or enabling socket listener threads.
 * TLS 1.3 handshakes with an unknown key exchange are omitted.
 */
final class NonPostQuantumHandshake {

    private static final SafeLogger log = SafeLoggerFactory.get(NonPostQuantumHandshake.class);

    static void maybeLog(
            String contextName,
            SSLSession session,
            @Nullable String peerHost,
            int peerPort,
            String cipherSuite,
            String protocol,
            String keyExchange) {
        if (!log.isDebugEnabled() || !shouldLog(protocol, keyExchange)) {
            return;
        }
        log.debug(
                "TLS handshake completed without TLS 1.3 post-quantum key exchange",
                SafeArg.of("context", contextName),
                SafeArg.of("cipherSuite", cipherSuite),
                SafeArg.of("protocol", protocol),
                SafeArg.of("keyExchange", keyExchange),
                UnsafeArg.of("peerHost", peerHost),
                UnsafeArg.of("peerPort", peerPort),
                UnsafeArg.of("peerPrincipal", getPeerPrincipalName(session)),
                UnsafeArg.of("requestedServerNames", getRequestedServerNames(session)));
    }

    static boolean shouldLog(String protocol, String keyExchange) {
        return !"TLSv1.3".equals(protocol)
                || (!TlsHandshakeInspector.KEY_EXCHANGE_UNKNOWN.equals(keyExchange)
                        && !TlsHandshakeInspector.isPostQuantumKeyExchange(keyExchange));
    }

    static @Nullable String getPeerPrincipalName(SSLSession session) {
        try {
            Principal principal = session.getPeerPrincipal();
            return principal != null ? principal.getName() : null;
        } catch (SSLPeerUnverifiedException _e) {
            return null;
        }
    }

    static List<String> getRequestedServerNames(SSLSession session) {
        if (!(session instanceof ExtendedSSLSession extendedSession)) {
            return List.of();
        }
        List<SNIServerName> serverNames;
        try {
            serverNames = extendedSession.getRequestedServerNames();
        } catch (UnsupportedOperationException _e) {
            return List.of();
        }
        if (serverNames == null || serverNames.isEmpty()) {
            return List.of();
        }
        List<String> result = new ArrayList<>(serverNames.size());
        for (SNIServerName serverName : serverNames) {
            if (serverName instanceof SNIHostName hostName) {
                result.add(hostName.getAsciiName());
            } else {
                result.add(serverName.toString());
            }
        }
        return result;
    }

    private NonPostQuantumHandshake() {}
}
