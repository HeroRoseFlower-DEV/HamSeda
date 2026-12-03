package com.hamseda.walkie.transport

/**
 * Pure radio policy shared by production transports and JVM tests.
 *
 * The public Wi-Fi P2P API can force 2.4 GHz starting at API 29. No hidden
 * fields or reflection are used on Android 8/9: Wi-Fi Direct is unavailable
 * there so the product's 2.4 GHz-only promise remains true.
 */
internal object LongRangeRadioPolicy {
    fun canEnforceWifiDirect24Ghz(apiLevel: Int): Boolean = apiLevel >= 29

    fun isWifi24GhzFrequency(frequencyMhz: Int): Boolean =
        frequencyMhz in 2400..2500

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
