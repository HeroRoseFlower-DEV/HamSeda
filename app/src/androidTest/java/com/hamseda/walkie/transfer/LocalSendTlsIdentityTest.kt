package com.hamseda.walkie.transfer

import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.cert.X509Certificate
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

@RunWith(AndroidJUnit4::class)
class LocalSendTlsIdentityTest {

    @Test
    fun androidKeystoreIdentityCompletesMutualTlsHandshake() = runBlocking {
        val identity = LocalSendTlsIdentity()
        val certificate = identity.certificate
        certificate.checkValidity()

        val tlsServer = identity.createContext { certificate }
        val tlsClient = identity.createContext { certificate }
        val listener = tlsServer.serverSocketFactory.createServerSocket(
            0,
            1,
            InetAddress.getByName("127.0.0.1"),
        ) as SSLServerSocket

        try {
            val protocols = listener.supportedProtocols
                .filter { it == "TLSv1.2" || it == "TLSv1.3" }
                .toTypedArray()
            assertFalse("Android must support TLS 1.2 or newer", protocols.isEmpty())
            listener.enabledProtocols = protocols
            listener.needClientAuth = true
            listener.soTimeout = SOCKET_TIMEOUT_MS

            val serverTask = async(Dispatchers.IO) {
                val acceptedSocket = listener.accept() as SSLSocket
                acceptedSocket.use { accepted ->
                    accepted.soTimeout = SOCKET_TIMEOUT_MS
                    accepted.enabledProtocols = accepted.supportedProtocols
                        .filter { it == "TLSv1.2" || it == "TLSv1.3" }
                        .toTypedArray()
                    accepted.startHandshake()
                    val peerCertificate = accepted.session.peerCertificates
                        .firstOrNull() as? X509Certificate
                    assertTrue("client certificate must be presented", peerCertificate != null)
                    assertArrayEquals(certificate.encoded, peerCertificate!!.encoded)
                }
            }

            val clientTask = async(Dispatchers.IO) {
                (tlsClient.socketFactory.createSocket() as SSLSocket).use { client ->
                    client.connect(
                        InetSocketAddress("127.0.0.1", listener.localPort),
                        SOCKET_TIMEOUT_MS,
                    )
                    client.soTimeout = SOCKET_TIMEOUT_MS
                    client.enabledProtocols = client.supportedProtocols
                        .filter { it == "TLSv1.2" || it == "TLSv1.3" }
                        .toTypedArray()
                    client.startHandshake()
                    val peerCertificate = client.session.peerCertificates
                        .firstOrNull() as? X509Certificate
                    assertTrue("server certificate must be presented", peerCertificate != null)
                    assertArrayEquals(certificate.encoded, peerCertificate!!.encoded)
                }
            }

            withTimeout(TEST_TIMEOUT_MS) {
                clientTask.await()
                serverTask.await()
            }
        } finally {
            listener.close()
        }
    }


    @Test
    fun handshakeFailsClosedWhenPeerCertificateIsNotPinned() = runBlocking {
        val identity = LocalSendTlsIdentity()
        val certificate = identity.certificate
        val tlsServer = identity.createContext { certificate }
        // A missing authenticated peer certificate must never fall back to
        // system trust or silently accept the self-signed server certificate.
        val unpinnedClient = identity.createContext { null }
        val listener = tlsServer.serverSocketFactory.createServerSocket(
            0,
            1,
            InetAddress.getByName("127.0.0.1"),
        ) as SSLServerSocket

        try {
            val protocols = listener.supportedProtocols
                .filter { it == "TLSv1.2" || it == "TLSv1.3" }
                .toTypedArray()
            assertFalse("Android must support TLS 1.2 or newer", protocols.isEmpty())
            listener.enabledProtocols = protocols
            listener.needClientAuth = true
            listener.soTimeout = SOCKET_TIMEOUT_MS

            val serverTask = async(Dispatchers.IO) {
                runCatching {
                    (listener.accept() as SSLSocket).use { accepted ->
                        accepted.soTimeout = SOCKET_TIMEOUT_MS
                        accepted.startHandshake()
                    }
                }.exceptionOrNull()
            }
            val clientTask = async(Dispatchers.IO) {
                runCatching {
                    (unpinnedClient.socketFactory.createSocket() as SSLSocket).use { client ->
                        client.connect(
                            InetSocketAddress("127.0.0.1", listener.localPort),
                            SOCKET_TIMEOUT_MS,
                        )
                        client.soTimeout = SOCKET_TIMEOUT_MS
                        client.enabledProtocols = client.supportedProtocols
                            .filter { it == "TLSv1.2" || it == "TLSv1.3" }
                            .toTypedArray()
                        client.startHandshake()
                    }
                }.exceptionOrNull()
            }

            withTimeout(TEST_TIMEOUT_MS) {
                val clientFailure = clientTask.await()
                assertNotNull("TLS must reject a peer when no authenticated certificate pin exists", clientFailure)
                assertTrue(
                    "expected an SSL handshake rejection, got ${clientFailure?.javaClass?.simpleName}",
                    clientFailure is SSLHandshakeException,
                )
                val serverFailure = serverTask.await()
                assertNotNull("the server must also reject the incomplete mutual-TLS handshake", serverFailure)
            }
        } finally {
            listener.close()
        }
    }

    private companion object {
        const val SOCKET_TIMEOUT_MS = 5_000
        const val TEST_TIMEOUT_MS = 15_000L
    }
}
