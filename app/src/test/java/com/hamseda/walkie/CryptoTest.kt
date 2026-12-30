package com.hamseda.walkie

import com.hamseda.walkie.crypto.HandshakeReplayGuard
import com.hamseda.walkie.crypto.Hkdf
import com.hamseda.walkie.crypto.ReplayProtection
import com.hamseda.walkie.crypto.SessionCrypto
import com.hamseda.walkie.proto.Protocol
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.AEADBadTagException
import java.util.Locale

class CryptoTest {

    private fun ecdhPair(): Triple<SessionCryptoKeys, SessionCryptoKeys, ByteArray> {
        val a = SessionCrypto.generateEphemeralKeyPair()
        val b = SessionCrypto.generateEphemeralKeyPair()
        val pubA = SessionCrypto.encodePublicKey(a.public)
        val pubB = SessionCrypto.encodePublicKey(b.public)
        val secretA = SessionCrypto.agreeSharedSecret(a, SessionCrypto.decodePublicKey(pubB))
        val secretB = SessionCrypto.agreeSharedSecret(b, SessionCrypto.decodePublicKey(pubA))
        assertArrayEquals(secretA, secretB)
        val nonceA = SessionCrypto.newNonce16()
        val nonceB = SessionCrypto.newNonce16()
        val keysA = SessionCrypto.deriveKeys(secretA, nonceA, nonceB)
        val keysB = SessionCrypto.deriveKeys(secretB, nonceB, nonceA)
        return Triple(
            SessionCryptoKeys(pubA, nonceA, keysA),
            SessionCryptoKeys(pubB, nonceB, keysB),
            secretA,
        )
    }

    private data class SessionCryptoKeys(
        val pub: ByteArray,
        val nonce: ByteArray,
        val keys: com.hamseda.walkie.crypto.SessionKeys,
    )

    @Test
    fun `both sides derive identical session keys`() {
        val (a, b, _) = ecdhPair()
        assertEquals(a.keys, b.keys)
    }

    @Test
    fun `key separation - audio and control keys differ`() {
        val (a, _, _) = ecdhPair()
        assertFalse(a.keys.audioKey.contentEquals(a.keys.controlKey))
        assertEquals(8, a.keys.sessionId.size)
        assertEquals(32, a.keys.sasSeed.size)
    }

    @Test
    fun `hkdf is deterministic`() {
        val ikm = ByteArray(32) { it.toByte() }
        val salt = ByteArray(16) { 7 }
        val info = "test".toByteArray()
        assertArrayEquals(
            Hkdf.derive(ikm, salt, info, 64),
            Hkdf.derive(ikm, salt, info, 64),
        )
    }

    @Test
    fun `hkdf matches RFC 5869 test case 1`() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = hexBytes("000102030405060708090a0b0c")
        val info = hexBytes("f0f1f2f3f4f5f6f7f8f9")
        val expected = hexBytes(
            "3cb25f25faacd57a90434f64d0362f2a" +
                "2d2d0a90cf1a5a4c5db02d56ecc4c5bf" +
                "34007208d5b887185865",
        )
        assertArrayEquals(expected, Hkdf.derive(ikm, salt, info, 42))
    }

    private fun hexBytes(value: String): ByteArray =
        value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `aes-gcm seal open roundtrip`() {
        val (a, _, _) = ecdhPair()
        val aad = "header".toByteArray()
        val plaintext = "hello hamseda".toByteArray()
        val sealed = SessionCrypto.seal(a.keys.audioKey, aad, plaintext)
        assertArrayEquals(plaintext, SessionCrypto.open(a.keys.audioKey, aad, sealed))
    }

    @Test
    fun `tampered ciphertext fails authentication`() {
        val (a, _, _) = ecdhPair()
        val aad = "header".toByteArray()
        val sealed = SessionCrypto.seal(a.keys.audioKey, aad, "data".toByteArray())
        sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 0x01).toByte()
        assertThrows(AEADBadTagException::class.java) {
            SessionCrypto.open(a.keys.audioKey, aad, sealed)
        }
    }

    @Test
    fun `wrong key fails authentication`() {
        val (a, b, _) = ecdhPair()
        // Derive a *different* session to get an unrelated key.
        val (_, b2, _) = ecdhPair()
        val aad = "header".toByteArray()
        val sealed = SessionCrypto.seal(a.keys.audioKey, aad, "data".toByteArray())
        assertThrows(AEADBadTagException::class.java) {
            SessionCrypto.open(b2.keys.audioKey, aad, sealed)
        }
        assertNotEquals(
            a.keys.audioKey.contentHashCode(),
            b2.keys.audioKey.contentHashCode(),
        )
    }

    @Test
    fun `wrong associated data fails authentication`() {
        val (a, _, _) = ecdhPair()
        val sealed = SessionCrypto.seal(a.keys.audioKey, "aad-1".toByteArray(), "data".toByteArray())
        assertThrows(AEADBadTagException::class.java) {
            SessionCrypto.open(a.keys.audioKey, "aad-2".toByteArray(), sealed)
        }
    }

    @Test
    fun `nonces are unique per seal`() {
        val (a, _, _) = ecdhPair()
        val aad = "h".toByteArray()
        val s1 = SessionCrypto.seal(a.keys.audioKey, aad, "same".toByteArray())
        val s2 = SessionCrypto.seal(a.keys.audioKey, aad, "same".toByteArray())
        assertFalse(s1.contentEquals(s2))
    }

    @Test
    fun `key commitment binds key nonce hello and salt`() {
        val (a, b, _) = ecdhPair()
        val hello = byteArrayOf(Protocol.VERSION, 0)
        val salt = SessionCrypto.newCommitmentSalt()
        val original = SessionCrypto.keyCommitment(a.pub, a.nonce, hello, salt)
        val repeated = SessionCrypto.keyCommitment(a.pub, a.nonce, hello, salt)
        assertArrayEquals(original, repeated)
        assertEquals(SessionCrypto.COMMITMENT_BYTES, original.size)
        val changedNonce = a.nonce.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val changedHello = byteArrayOf(Protocol.VERSION, 1)
        val changedSalt = salt.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val changedPub = a.pub.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
        assertFalse(original.contentEquals(SessionCrypto.keyCommitment(a.pub, changedNonce, hello, salt)))
        assertFalse(original.contentEquals(SessionCrypto.keyCommitment(a.pub, a.nonce, changedHello, salt)))
        assertFalse(original.contentEquals(SessionCrypto.keyCommitment(a.pub, a.nonce, hello, changedSalt)))
        assertFalse(original.contentEquals(SessionCrypto.keyCommitment(changedPub, a.nonce, hello, salt)))
        original.fill(0); repeated.fill(0); salt.fill(0); changedSalt.fill(0)
        changedNonce.fill(0); changedPub.fill(0)
        a.keys.wipe(); b.keys.wipe()
    }

    @Test
    fun `both sides compute the same SAS`() {
        val (a, b, _) = ecdhPair()
        val sasA = SessionCrypto.shortAuthString(a.keys.sasSeed)
        val sasB = SessionCrypto.shortAuthString(b.keys.sasSeed)
        assertEquals(sasA, sasB)
        assertEquals(6, sasA.length)
        assertTrue(sasA.all { it.isDigit() })
    }

    @Test
    fun `SAS digits are stable across device locales`() {
        val oldLocale = Locale.getDefault()
        val seed = ByteArray(32) { (it * 7).toByte() }
        try {
            Locale.setDefault(Locale.forLanguageTag("fa-IR"))
            val fa = SessionCrypto.shortAuthString(seed)
            Locale.setDefault(Locale.US)
            val en = SessionCrypto.shortAuthString(seed)
            assertEquals(fa, en)
            assertTrue(fa.matches(Regex("[0-9]{6}")))
        } finally {
            Locale.setDefault(oldLocale)
        }
    }

    @Test
    fun `different transcripts give different SAS with overwhelming probability`() {
        val (a, _, _) = ecdhPair()
        val (_, b2, _) = ecdhPair()
        assertNotEquals(
            SessionCrypto.shortAuthString(a.keys.sasSeed),
            SessionCrypto.shortAuthString(b2.keys.sasSeed),
        )
    }

    @Test
    fun `transcript binds key nonce association and HELLO negotiation`() {
        val (a, b, _) = ecdhPair()
        val helloA = byteArrayOf(Protocol.VERSION, 0)
        val helloB = byteArrayOf(Protocol.VERSION, 1)
        val t1 = SessionCrypto.transcriptHash(a.pub, b.pub, a.nonce, b.nonce, helloA, helloB)
        val t2 = SessionCrypto.transcriptHash(b.pub, a.pub, b.nonce, a.nonce, helloB, helloA)
        assertArrayEquals(t1, t2)

        assertFalse(t1.contentEquals(SessionCrypto.transcriptHash(
            a.pub, b.pub, b.nonce, a.nonce, helloA, helloB,
        )))
        val changedHelloB = byteArrayOf(Protocol.VERSION, 0)
        assertFalse(t1.contentEquals(SessionCrypto.transcriptHash(
            a.pub, b.pub, a.nonce, b.nonce, helloA, changedHelloB,
        )))
        val tamperedPub = b.pub.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFalse(t1.contentEquals(SessionCrypto.transcriptHash(
            a.pub, tamperedPub, a.nonce, b.nonce, helloA, helloB,
        )))
        t1.fill(0)
        t2.fill(0)
    }

    @Test
    fun `roles are complementary and deterministic`() {
        val (a, b, _) = ecdhPair()
        val roleA = SessionCrypto.myRole(a.pub, b.pub)
        val roleB = SessionCrypto.myRole(b.pub, a.pub)
        assertNotEquals(roleA, roleB)
        assertTrue(roleA in setOf<Byte>(0, 1))
    }

    @Test
    fun `malformed public key is rejected`() {
        assertThrows(Exception::class.java) {
            SessionCrypto.decodePublicKey(ByteArray(10) { 1 })
        }
        assertThrows(IllegalArgumentException::class.java) {
            SessionCrypto.decodePublicKey(ByteArray(300))
        }
    }

    @Test
    fun `public keys on a different EC curve are rejected`() {
        val otherCurve = java.security.KeyPairGenerator.getInstance("EC").apply {
            initialize(java.security.spec.ECGenParameterSpec("secp521r1"))
        }.generateKeyPair()
        assertThrows(java.security.InvalidKeyException::class.java) {
            SessionCrypto.decodePublicKey(otherCurve.public.encoded)
        }
    }

    @Test
    fun `off-curve public key point is rejected`() {
        // Take a valid P-256 X.509 encoding and perturb the last byte of
        // the Y coordinate: the encoding still parses as EC, but the
        // point no longer satisfies the curve equation.
        val valid = SessionCrypto.encodePublicKey(
            SessionCrypto.generateEphemeralKeyPair().public,
        )
        SessionCrypto.decodePublicKey(valid) // sanity: unmodified key accepted
        val offCurve = valid.copyOf()
        offCurve[offCurve.lastIndex] = (offCurve[offCurve.lastIndex] + 1).toByte()
        assertThrows(java.security.InvalidKeyException::class.java) {
            SessionCrypto.decodePublicKey(offCurve)
        }
    }

    @Test
    fun `degenerate all-zero shared secret is rejected`() {
        assertThrows(IllegalArgumentException::class.java) {
            SessionCrypto.deriveKeys(
                ByteArray(32),
                SessionCrypto.newNonce16(),
                SessionCrypto.newNonce16(),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SessionCrypto.deriveKeys(
                ByteArray(0),
                SessionCrypto.newNonce16(),
                SessionCrypto.newNonce16(),
            )
        }
    }

    @Test
    fun `wipe zeroes key material`() {
        val (a, _, _) = ecdhPair()
        a.keys.wipe()
        assertTrue(a.keys.audioKey.all { it == 0.toByte() })
        assertTrue(a.keys.controlKey.all { it == 0.toByte() })
        assertTrue(a.keys.sessionId.all { it == 0.toByte() })
        assertTrue(a.keys.sasSeed.all { it == 0.toByte() })
        a.keys.wipe() // idempotent
    }
}

class ReplayProtectionTest {

    @Test
    fun `in-order frames accepted`() {
        val r = ReplayProtection()
        assertTrue(r.accept(0))
        assertTrue(r.accept(1))
        assertTrue(r.accept(2))
    }

    @Test
    fun `duplicate is rejected`() {
        val r = ReplayProtection()
        assertTrue(r.accept(5))
        assertFalse(r.accept(5))
    }

    @Test
    fun `too-old frame is rejected`() {
        val r = ReplayProtection(windowSize = 8)
        repeat(20) { r.accept(it.toLong()) }
        assertFalse(r.accept(5)) // 5 <= 19 - 8
    }

    @Test
    fun `out-of-order within window is accepted once`() {
        val r = ReplayProtection(windowSize = 8)
        assertTrue(r.accept(10))
        assertTrue(r.accept(12)) // gap
        assertTrue(r.accept(11)) // fills the gap
        assertFalse(r.accept(11)) // now a duplicate
    }

    @Test
    fun `far jump resets the window`() {
        val r = ReplayProtection(windowSize = 8)
        assertTrue(r.accept(3))
        assertTrue(r.accept(1000))
        assertTrue(r.accept(1001))
        assertFalse(r.accept(3)) // ancient history
    }

    @Test
    fun `uint32 rollover accepts new frames and rejects duplicates`() {
        val r = ReplayProtection(windowSize = 8)
        assertTrue(r.accept(0xFFFFFFFEL))
        assertTrue(r.accept(0xFFFFFFFFL))
        assertTrue(r.accept(0L))
        assertTrue(r.accept(1L))
        assertFalse(r.accept(0xFFFFFFFFL))
        assertFalse(r.accept(0L))
        assertFalse(r.accept(0xFFFFFFF0L)) // more than one window behind
    }

    @Test
    fun `uint32 rollover still allows unseen in-window reordering once`() {
        val r = ReplayProtection(windowSize = 8)
        assertTrue(r.accept(0xFFFFFFFEL))
        assertTrue(r.accept(1L))
        assertTrue(r.accept(0L))
        assertTrue(r.accept(0xFFFFFFFFL))
        assertFalse(r.accept(0L))
        assertFalse(r.accept(0xFFFFFFFFL))
    }

    @Test
    fun `large forward jump across rollover clears the old replay window`() {
        val r = ReplayProtection(windowSize = 8)
        assertTrue(r.accept(0xFFFFFFFEL))
        assertTrue(r.accept(20L)) // forward distance is 22 across rollover
        assertFalse(r.accept(0xFFFFFFFEL))
        assertTrue(r.accept(21L))
    }

    @Test
    fun `reset clears state`() {
        val r = ReplayProtection()
        assertTrue(r.accept(7))
        r.reset()
        assertTrue(r.accept(7))
    }
}

class HandshakeReplayGuardTest {

    private fun material(seed: Int): Array<ByteArray> = arrayOf(
        ByteArray(32) { (seed + it).toByte() }, // commitment
        ByteArray(91) { (seed * 3 + it).toByte() }, // ephemeral public key
        ByteArray(16) { (seed * 5 + it).toByte() }, // identity id
        ByteArray(16) { (seed * 7 + it).toByte() }, // handshake nonce
    )

    @Test
    fun `fresh material is not a replay`() {
        val guard = HandshakeReplayGuard()
        val (commitment, pub, identity, nonce) = material(1)
        assertFalse(guard.isReplayedCommitment(commitment))
        assertFalse(guard.isReplayedReveal(pub, identity, nonce))
    }

    @Test
    fun `verified material is rejected on a later attempt`() {
        val guard = HandshakeReplayGuard()
        val (commitment, pub, identity, nonce) = material(2)
        guard.recordVerifiedReveal(commitment, pub, identity, nonce)
        assertTrue(guard.isReplayedCommitment(commitment))
        assertTrue(guard.isReplayedReveal(pub, identity, nonce))
    }

    @Test
    fun `same ephemeral key under a fresh commitment is still a replay`() {
        val guard = HandshakeReplayGuard()
        val (commitment, pub, identity, nonce) = material(3)
        guard.recordVerifiedReveal(commitment, pub, identity, nonce)
        val (freshCommitment, _, _, freshNonce) = material(40)
        assertFalse(guard.isReplayedCommitment(freshCommitment))
        assertTrue(guard.isReplayedReveal(pub, identity, freshNonce))
    }

    @Test
    fun `same identity and nonce with a fresh key is still a replay`() {
        val guard = HandshakeReplayGuard()
        val (commitment, pub, identity, nonce) = material(4)
        guard.recordVerifiedReveal(commitment, pub, identity, nonce)
        val (_, freshPub, _, _) = material(50)
        assertTrue(guard.isReplayedReveal(freshPub, identity, nonce))
    }

    @Test
    fun `legitimate reconnect with fresh material is accepted`() {
        val guard = HandshakeReplayGuard()
        val first = material(5)
        guard.recordVerifiedReveal(first[0], first[1], first[2], first[3])
        // Same identity id (stable across sessions), everything else fresh:
        // this is exactly a legitimate reconnect and must not be blocked.
        val second = material(60)
        assertFalse(guard.isReplayedCommitment(second[0]))
        assertFalse(guard.isReplayedReveal(second[1], first[2], second[3]))
    }

    @Test
    fun `cache is bounded and evicts oldest first`() {
        val guard = HandshakeReplayGuard(capacity = 2)
        val attempts = (0 until 3).map { material(10 + it * 17) }
        attempts.forEach { guard.recordVerifiedReveal(it[0], it[1], it[2], it[3]) }
        assertFalse(guard.isReplayedCommitment(attempts[0][0]))
        assertTrue(guard.isReplayedCommitment(attempts[1][0]))
        assertTrue(guard.isReplayedCommitment(attempts[2][0]))
    }
}
