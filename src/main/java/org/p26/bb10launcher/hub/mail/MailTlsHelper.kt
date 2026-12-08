/*
 * SPDX-FileCopyrightText: 2026 Zinwa P26 Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.p26.bb10launcher.hub.mail

import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Shared TLS socket factory & `STARTTLS`/`STLS` upgrader enforcing:
 * 1. `SSLParameters.endpointIdentificationAlgorithm = "HTTPS"` prior to TLS handshake.
 * 2. Post-handshake RFC 2818 / RFC 6125 hostname verification via
 *    `HttpsURLConnection.getDefaultHostnameVerifier()`.
 */
internal object MailTlsHelper {

    fun connectVerifiedTls(
        host: String,
        port: Int,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): SSLSocket {
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(host, port), connectTimeoutMs)
            return upgradeToVerifiedTls(raw, host, port, readTimeoutMs)
        } catch (t: Throwable) {
            runCatching { raw.close() }
            throw t
        }
    }

    fun upgradeToVerifiedTls(
        plainSocket: Socket,
        host: String,
        port: Int,
        readTimeoutMs: Int,
    ): SSLSocket {
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val sslSocket = (sslFactory.createSocket(plainSocket, host, port, true) as SSLSocket)
        try {
            sslSocket.soTimeout = readTimeoutMs
            sslSocket.sslParameters = sslSocket.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
            }
            sslSocket.startHandshake()
            val session = sslSocket.session
            if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, session)) {
                throw SSLPeerUnverifiedException(
                    "TLS certificate hostname verification failed for host '$host'",
                )
            }
            return sslSocket
        } catch (t: Throwable) {
            runCatching { sslSocket.close() }
            throw t
        }
    }
}
