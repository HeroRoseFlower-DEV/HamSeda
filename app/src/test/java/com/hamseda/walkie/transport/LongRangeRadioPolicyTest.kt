package com.hamseda.walkie.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LongRangeRadioPolicyTest {

    @Test
    fun wifiDirectBandLockIsOnlyPubliclyAvailableFromAndroid10() {
        assertFalse(LongRangeRadioPolicy.canEnforceWifiDirect24Ghz(26))
        assertFalse(LongRangeRadioPolicy.canEnforceWifiDirect24Ghz(27))
        assertFalse(LongRangeRadioPolicy.canEnforceWifiDirect24Ghz(28))
        assertTrue(LongRangeRadioPolicy.canEnforceWifiDirect24Ghz(29))
        assertTrue(LongRangeRadioPolicy.canEnforceWifiDirect24Ghz(37))
    }

    @Test
    fun wifiDirectRemainsAvailableOnAndroid8And9WithFrameworkSelectedBand() {
        assertTrue(LongRangeRadioPolicy.acceptsWifiDirectGroupFrequency(26, null))
        assertTrue(LongRangeRadioPolicy.acceptsWifiDirectGroupFrequency(27, null))
        assertTrue(LongRangeRadioPolicy.acceptsWifiDirectGroupFrequency(28, null))
        assertTrue(LongRangeRadioPolicy.acceptsWifiDirectGroupFrequency(29, 2412))
        assertFalse(LongRangeRadioPolicy.acceptsWifiDirectGroupFrequency(29, null))
        assertFalse(LongRangeRadioPolicy.acceptsWifiDirectGroupFrequency(29, 5180))
    }

    @Test
    fun onlyThe24GhzFrequencyRangeIsAccepted() {
        assertTrue(LongRangeRadioPolicy.isWifi24GhzFrequency(2412))
        assertTrue(LongRangeRadioPolicy.isWifi24GhzFrequency(2484))
        assertFalse(LongRangeRadioPolicy.isWifi24GhzFrequency(2399))
        assertFalse(LongRangeRadioPolicy.isWifi24GhzFrequency(2501))
        assertFalse(LongRangeRadioPolicy.isWifi24GhzFrequency(5180))
    }

    @Test
    fun codedPhyRequiresAndroid10AndBothControllerCapabilities() {
        assertFalse(LongRangeRadioPolicy.supportsBluetoothLeLongRange(28, true, true))
        assertFalse(LongRangeRadioPolicy.supportsBluetoothLeLongRange(29, false, true))
        assertFalse(LongRangeRadioPolicy.supportsBluetoothLeLongRange(29, true, false))
        assertTrue(LongRangeRadioPolicy.supportsBluetoothLeLongRange(29, true, true))
    }

    @Test
    fun staleOrFailedLeCallbacksCannotContinueAnOutgoingAttempt() {
        assertTrue(
            isCurrentLeConnectionAttempt(
                expectedGeneration = 4L,
                currentGeneration = 4L,
                state = TransportState.CONNECTING,
            ),
        )
        assertFalse(
            isCurrentLeConnectionAttempt(
                expectedGeneration = 4L,
                currentGeneration = 5L,
                state = TransportState.CONNECTING,
            ),
        )
        assertFalse(
            isCurrentLeConnectionAttempt(
                expectedGeneration = 4L,
                currentGeneration = 4L,
                state = TransportState.FAILED,
            ),
        )
        assertFalse(
            isCurrentLeConnectionAttempt(
                expectedGeneration = 4L,
                currentGeneration = 4L,
                state = TransportState.IDLE,
            ),
        )
        assertFalse(
            isCurrentLeConnectionAttempt(
                expectedGeneration = 4L,
                currentGeneration = 4L,
                state = TransportState.CONNECTED,
            ),
        )
    }

    @Test
    fun leDynamicPsmIsEncodedAndDecodedInNetworkByteOrder() {
        val encoded = LongRangeRadioPolicy.encodeLePsm(0x0081)
        assertArrayEquals(byteArrayOf(0x00, 0x81.toByte()), encoded)
        assertEquals(0x0081, LongRangeRadioPolicy.decodeLePsm(encoded))
        assertNull(LongRangeRadioPolicy.decodeLePsm(byteArrayOf(0x00)))
        assertEquals(0x0080, LongRangeRadioPolicy.decodeLePsm(byteArrayOf(0x00, 0x80.toByte())))
        assertFalse(LongRangeRadioPolicy.isValidLeDynamicPsm(0x0101))
    }
}
