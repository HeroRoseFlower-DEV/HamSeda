package com.hamseda.walkie

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.hamseda.walkie.audio.AudioCodec
import com.hamseda.walkie.audio.OpusCodec
import com.hamseda.walkie.crypto.SessionCrypto
import com.hamseda.walkie.data.msg.MessageDatabase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Android-runtime checks executed by `:app:connectedDebugAndroidTest` on the
 * CI emulator and suitable physical devices. These verify that the platform
 * crypto provider and packaged native Opus codec behave in an Android process;
 * JVM unit tests cannot prove JNI loading or device-provider behavior.
 */
@RunWith(AndroidJUnit4::class)
class HamSedaInstrumentedTest {

    @get:Rule
    val runtimePermissionRule: GrantPermissionRule =
        GrantPermissionRule.grant(*runtimePermissionsForCurrentApi())

    /**
     * Use only permission names that are runtime permissions on the emulator's
     * Android release. This keeps the same instrumentation suite runnable on
     * the Android 8 minimum-SDK emulator as well as current Android images.
     */
    private fun runtimePermissionsForCurrentApi(): Array<String> = buildList {
        add(android.Manifest.permission.RECORD_AUDIO)
        when {
            android.os.Build.VERSION.SDK_INT >= 33 ->
                add(android.Manifest.permission.NEARBY_WIFI_DEVICES)
            android.os.Build.VERSION.SDK_INT >= 31 -> {
                add(android.Manifest.permission.ACCESS_FINE_LOCATION)
                add(android.Manifest.permission.ACCESS_COARSE_LOCATION)
            }
            else -> add(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            add(android.Manifest.permission.BLUETOOTH_SCAN)
            add(android.Manifest.permission.BLUETOOTH_CONNECT)
        }
        if (android.os.Build.VERSION.SDK_INT >= 37) {
            add(android.Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }.distinct().toTypedArray()

    @Test
    fun appContext_isCorrect() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.hamseda.walkie", ctx.packageName)
    }

    @Test
    fun manifestDeclaresCoreRuntimePermissions() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val requested = context.packageManager
            .getPackageInfo(context.packageName, android.content.pm.PackageManager.GET_PERMISSIONS)
            .requestedPermissions
            .orEmpty()
            .toSet()

        assertTrue("microphone permission must be declared", requested.contains(android.Manifest.permission.RECORD_AUDIO))
        assertTrue("Wi-Fi Direct nearby permission must be declared", requested.contains(android.Manifest.permission.NEARBY_WIFI_DEVICES))
        assertTrue("Bluetooth scan permission must be declared", requested.contains(android.Manifest.permission.BLUETOOTH_SCAN))
        assertTrue("Bluetooth connect permission must be declared", requested.contains(android.Manifest.permission.BLUETOOTH_CONNECT))
        assertTrue("wake lock permission must be declared", requested.contains(android.Manifest.permission.WAKE_LOCK))
        assertTrue("Android 17 local-network permission must be declared", requested.contains(android.Manifest.permission.ACCESS_LOCAL_NETWORK))
    }

    @Test
    fun mainActivitySurvivesLifecycleRecreation() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull("activity should be created", activity.window)
            }
            // Force the production Room database open while the Activity and
            // bound VoiceService are alive. This exercises the real onOpen
            // encryption callback, not only the isolated migration fixture.
            val database = MessageDatabase.get(
                InstrumentationRegistry.getInstrumentation().targetContext,
            )
            runBlocking {
                assertTrue("production database should be queryable", database.messageDao().outboxCount() >= 0)
            }
            scenario.recreate()
            scenario.onActivity { activity ->
                assertNotNull("recreated activity should own a window", activity.window)
            }
        }
    }

    @Test
    fun platformCrypto_supportsRequiredPrimitives() {
        // ECDH P-256 + AES-256-GCM on the device's own provider.
        val a = SessionCrypto.generateEphemeralKeyPair()
        val b = SessionCrypto.generateEphemeralKeyPair()
        val secret = SessionCrypto.agreeSharedSecret(
            a, SessionCrypto.decodePublicKey(SessionCrypto.encodePublicKey(b.public)),
        )
        val keys = SessionCrypto.deriveKeys(secret, SessionCrypto.newNonce16(), SessionCrypto.newNonce16())
        val aad = "instrumented".toByteArray()
        val sealed = SessionCrypto.seal(keys.audioKey, aad, "ping".toByteArray())
        assertNotNull(SessionCrypto.open(keys.audioKey, aad, sealed))
        keys.wipe()
    }

    @Test
    fun opusCodec_roundtripOnDevice() {
        val codec = OpusCodec()
        val pcm = ShortArray(AudioCodec.FRAME_SAMPLES) { (it % 50).toShort() }
        val decoded = codec.decode(codec.encode(pcm))
        assertEquals(AudioCodec.FRAME_SAMPLES, decoded.size)
        codec.close()
    }
}
