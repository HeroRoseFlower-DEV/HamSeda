package com.hamseda.walkie.transfer

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal

/**
 * Device-stable TLS identity for the LocalSend v2 HTTPS listener.
 *
 * The private key never leaves Android Keystore. The certificate is exchanged
 * only inside HamSeda's already authenticated AES-GCM control channel; its
 * exact DER bytes are then pinned for mutual TLS. No public CA or internet is
 * involved.
 */
internal class LocalSendTlsIdentity(
    private val alias: String = DEFAULT_ALIAS,
) {
    private val keyStore: KeyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply {
        load(null)
    }

    init {
        if (!keyStore.containsAlias(alias)) {
            generateIdentity()
        }
        check(keyStore.getKey(alias, null) != null) {
            "LocalSend TLS private key is unavailable"
        }
        // v1 keys were generated without DIGEST_NONE and cannot authenticate TLS.
        // Remove the obsolete alias only after the replacement identity is ready.
        if (alias == DEFAULT_ALIAS && keyStore.containsAlias(LEGACY_ALIAS)) {
            // Do not continue with two TLS identities: KeyManagerFactory must
            // never select the obsolete v1 key that cannot sign TLS digests.
            keyStore.deleteEntry(LEGACY_ALIAS)
            check(!keyStore.containsAlias(LEGACY_ALIAS)) {
                "Obsolete LocalSend TLS identity could not be removed"
            }
        }
    }

    val certificate: X509Certificate
        get() = keyStore.getCertificate(alias) as? X509Certificate
            ?: throw IllegalStateException("LocalSend TLS certificate is unavailable")

    val fingerprintHex: String
        get() = sha256Hex(certificate.encoded)

    /**
     * Both client and server sides use the same exact-certificate trust
     * decision. The expected certificate is provided by the paired session,
     * not by DNS, a system CA store, or a user-controlled request header.
     */
    fun createContext(expectedPeerCertificate: () -> X509Certificate?): SSLContext {
        val keyManagers = KeyManagerFactory.getInstance(
            KeyManagerFactory.getDefaultAlgorithm(),
        ).apply {
            init(keyStore, null)
        }.keyManagers

        val trustManager = object : X509TrustManager {
            override fun getAcceptedIssuers(): Array<X509Certificate> =
                expectedPeerCertificate()?.let { arrayOf(it) } ?: emptyArray()

            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
                verifyPinnedPeer(chain)
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                verifyPinnedPeer(chain)
            }

            private fun verifyPinnedPeer(chain: Array<out X509Certificate>) {
                val expected = expectedPeerCertificate()
                    ?: throw CertificateException("peer TLS identity has not been authenticated")
                val actual = chain.firstOrNull()
                    ?: throw CertificateException("peer did not provide a TLS certificate")
                try {
                    actual.checkValidity()
                    expected.checkValidity()
                } catch (error: Exception) {
                    throw CertificateException("peer TLS certificate is outside its validity period", error)
                }
                if (!MessageDigest.isEqual(expected.encoded, actual.encoded)) {
                    throw CertificateException("peer TLS certificate fingerprint mismatch")
                }
            }
        }

        return SSLContext.getInstance("TLS").apply {
            init(keyManagers, arrayOf(trustManager), SecureRandom())
        }
    }

    private fun generateIdentity() {
        val now = System.currentTimeMillis()
        val generator = KeyPairGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_EC,
            ANDROID_KEY_STORE,
        )
        generator.initialize(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY,
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                // Android TLS providers may pass a precomputed digest to the
                // Keystore ECDSA signer (NONEwithECDSA). Keep SHA-256 enabled
                // for the key certificate while authorizing TLS raw-digest signing.
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_NONE)
                .setCertificateSubject(X500Principal("CN=HamSeda LocalSend"))
                .setCertificateSerialNumber(BigInteger.valueOf(now.coerceAtLeast(1L)))
                .setCertificateNotBefore(Date(now - DAY_MS))
                .setCertificateNotAfter(Date(now + CERTIFICATE_LIFETIME_MS))
                .build(),
        )
        generator.generateKeyPair()
    }

    private fun sha256Hex(value: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(value).joinToString("") {
            "%02x".format(it)
        }

    private companion object {
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val DEFAULT_ALIAS = "hamseda.localsend.tls.v2"
        const val LEGACY_ALIAS = "hamseda.localsend.tls.v1"
        const val DAY_MS = 24L * 60L * 60L * 1000L
        const val CERTIFICATE_LIFETIME_MS = 10L * 365L * DAY_MS
    }
}
