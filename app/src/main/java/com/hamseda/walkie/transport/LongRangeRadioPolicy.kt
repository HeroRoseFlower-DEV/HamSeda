package com.hamseda.walkie.transport

/**
 * Pure radio policy shared by production transports and JVM tests.
 *
 * The public Wi-Fi P2P API can force 2.4 GHz starting at API 29. Android
 * 8/9 still support Wi-Fi Direct through the legacy config API, but the
 * operating band is selected by the framework on those versions. No hidden
 * fields or reflection are used.
 */
internal object LongRangeRadioPolicy {
    fun canEnforceWifiDirect24Ghz(apiLevel: Int): Boolean = apiLevel >= 29

    fun isWifi24GhzFrequency(frequencyMhz: Int): Boolean =
        frequencyMhz in 2400..2500

    /**
     * Android 10+ can enforce the 2.4 GHz group band through the public API.
     * On Android 8/9, preserve Wi-Fi Direct and accept the OS-selected channel
     * (including an unknown frequency if the framework does not report one).
     */
    fun acceptsWifiDirectGroupFrequency(apiLevel: Int, frequencyMhz: Int?): Boolean =
        if (canEnforceWifiDirect24Ghz(apiLevel)) {
            frequencyMhz != null && isWifi24GhzFrequency(frequencyMhz)
        } else {
            apiLevel >= 26
        }

    fun supportsBluetoothLeLongRange(
        apiLevel: Int,
        codedPhySupported: Boolean,
        extendedAdvertisingSupported: Boolean,
    ): Boolean =
        apiLevel >= 29 && codedPhySupported && extendedAdvertisingSupported

    /** LE Credit Based SPSM values: all values 0x0080..0x00FF are dynamic. */
    fun isValidLeDynamicPsm(psm: Int): Boolean =
        psm in 0x0080..0x00FF

    /** App-defined, network-byte-order encoding for the GATT PSM characteristic. */
    fun encodeLePsm(psm: Int): ByteArray {
        require(isValidLeDynamicPsm(psm)) { "invalid LE dynamic PSM: $psm" }
        return byteArrayOf((psm ushr 8).toByte(), psm.toByte())
    }

    fun decodeLePsm(value: ByteArray?): Int? {
        if (value == null || value.size != 2) return null
        val psm = ((value[0].toInt() and 0xFF) shl 8) or
            (value[1].toInt() and 0xFF)
        return psm.takeIf(::isValidLeDynamicPsm)
    }
}


/**
 * A client-side LE GATT/CoC callback belongs to an active outgoing attempt
 * only while both its generation and transport state still match. This
 * prevents delayed callbacks from reviving a failed or superseded attempt.
 */
internal fun isCurrentLeConnectionAttempt(
    expectedGeneration: Long,
    currentGeneration: Long,
    state: TransportState,
): Boolean =
    expectedGeneration == currentGeneration && state == TransportState.CONNECTING
