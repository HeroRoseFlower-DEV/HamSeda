package com.hamseda.walkie.util

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupPermissionPolicyTest {

    @Test
    fun api26_requestsFineLocationAndMicrophoneButNotStorageAtStartup() {
        assertEquals(
            listOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.RECORD_AUDIO,
            ),
            PermissionHelper.startupRuntimePermissionNames(26),
        )
    }

    @Test
    fun api28_keepsAndroid8And9OnTheLegacyFineLocationPath() {
        assertEquals(
            PermissionHelper.startupRuntimePermissionNames(26),
            PermissionHelper.startupRuntimePermissionNames(28),
        )
    }

    @Test
    fun api29And30_useFineLocationForLegacyDiscovery() {
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            PermissionHelper.wifiDirectRuntimePermissionNames(29),
        )
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            PermissionHelper.bluetoothRuntimePermissionNames(30, forDiscovery = true),
        )
    }

    @Test
    fun api31And32_requestApproximateAndPreciseLocationTogether() {
        val expected = listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        assertEquals(expected, PermissionHelper.wifiDirectRuntimePermissionNames(31))
        assertEquals(expected, PermissionHelper.wifiDirectRuntimePermissionNames(32))
    }

    @Test
    fun api31BluetoothDiscoveryAndConnectHaveDifferentPermissionSets() {
        assertEquals(
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            ),
            PermissionHelper.bluetoothRuntimePermissionNames(31, forDiscovery = true),
        )
        assertEquals(
            listOf(Manifest.permission.BLUETOOTH_CONNECT),
            PermissionHelper.bluetoothRuntimePermissionNames(31, forDiscovery = false),
        )
    }

    @Test
    fun api31StartupCombinesBluetoothAndLegacyWifiPermissions() {
        assertEquals(
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.RECORD_AUDIO,
            ),
            PermissionHelper.startupRuntimePermissionNames(31),
        )
    }

    @Test
    fun api33_usesNearbyWifiAndBluetoothPermissionsInsteadOfLocation() {
        assertEquals(
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.NEARBY_WIFI_DEVICES,
                Manifest.permission.RECORD_AUDIO,
            ),
            PermissionHelper.startupRuntimePermissionNames(33),
        )
    }

    @Test
    fun api36_doesNotRequireApi37LocalNetworkPermission() {
        assertTrue(
            Manifest.permission.ACCESS_LOCAL_NETWORK !in
                PermissionHelper.startupRuntimePermissionNames(36),
        )
    }

    @Test
    fun api37_requiresLocalNetworkPermissionBeforeMainUi() {
        assertEquals(
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.NEARBY_WIFI_DEVICES,
                Manifest.permission.ACCESS_LOCAL_NETWORK,
                Manifest.permission.RECORD_AUDIO,
            ),
            PermissionHelper.startupRuntimePermissionNames(37),
        )
    }

    @Test
    fun api37_policyIsStableForFuturePlatformVersions() {
        assertEquals(
            PermissionHelper.startupRuntimePermissionNames(37),
            PermissionHelper.startupRuntimePermissionNames(100),
        )
    }
}
