package com.hamseda.walkie.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Version-aware runtime permission mapping.
 *
 * Wi-Fi Direct discovery/connect:
 * - API 33+: NEARBY_WIFI_DEVICES (declared neverForLocation — no location use)
 * - API 26–32: ACCESS_FINE_LOCATION. On API 31–32, request COARSE and FINE
 *   together because Android 12+ treats them as one location request.
 *
 * Bluetooth Classic:
 * - API 31+: BLUETOOTH_SCAN (discovery), BLUETOOTH_CONNECT (connect + device
 *   info), BLUETOOTH_ADVERTISE only when this phone is made discoverable.
 * - API 26–30: BLUETOOTH + BLUETOOTH_ADMIN (install-time) and
 *   ACCESS_FINE_LOCATION for discovery.
 *
 * Microphone: RECORD_AUDIO, requested during first-run setup before entering
 * the app. Audio capture itself still starts only during push-to-talk.
 * Notifications: POST_NOTIFICATIONS on API 33+ for the foreground service notification.
 *
 * Local network (API 37+): Android 17 blocks local-network access by
 * default for apps targeting API 37 — including TCP connections to Wi-Fi
 * Direct group addresses. ACCESS_LOCAL_NETWORK must be declared and
 * requested at runtime before any P2P socket is opened. Apps targeting
 * API ≤ 36 keep implicit access through INTERNET.
 */
object PermissionHelper {

    /** API level where ACCESS_LOCAL_NETWORK enforcement begins. */
    const val LOCAL_NETWORK_SDK = 37

    /**
     * Pure policy mapping, separated from permission-state checks so the API
     * boundary can be regression-tested on any JVM/Android test runtime.
     *
     * The returned list is the set of runtime permissions the startup gate
     * must have before showing the main UI. Keep this in sync with the
     * individual discovery/connect helpers below.
     */
    internal fun wifiDirectRuntimePermissionNames(sdkInt: Int): List<String> = when {
        sdkInt >= 33 -> listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        sdkInt >= 31 -> listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        else -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    internal fun bluetoothRuntimePermissionNames(
        sdkInt: Int,
        forDiscovery: Boolean,
    ): List<String> = when {
        sdkInt >= 31 -> buildList {
            if (forDiscovery) add(Manifest.permission.BLUETOOTH_SCAN)
            // CONNECT is needed for RFCOMM operations and device metadata.
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        forDiscovery && sdkInt >= 23 -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        else -> emptyList()
    }

    /**
     * Pure startup policy composed from the same per-transport mappings used
     * by the live preflight checks. Tests therefore exercise the exact policy
     * consumed by discovery/connect, not a parallel copy of it.
     */
    internal fun startupRuntimePermissionNames(sdkInt: Int): List<String> = buildList {
        addAll(bluetoothRuntimePermissionNames(sdkInt, forDiscovery = true))
        addAll(wifiDirectRuntimePermissionNames(sdkInt))
        if (sdkInt >= LOCAL_NETWORK_SDK) {
            add(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
        add(Manifest.permission.RECORD_AUDIO)
        // WRITE_EXTERNAL_STORAGE is intentionally not a startup permission.
        // It is requested only when a user accepts a file offer using the
        // default public Downloads destination on Android 8/9.
    }.distinct()

    /**
     * Core runtime permissions used by the first-run gate. The separate
     * BLUETOOTH_ADVERTISE permission is requested only when the user explicitly
     * chooses to make this phone discoverable while waiting for an incoming
     * Bluetooth connection.
     *
     * Android groups nearby-device permissions in the system UI where
     * applicable, but microphone access is a separate user decision. Legacy
     * Android versions need location for radio discovery; Android 13+ uses
     * NEARBY_WIFI_DEVICES for Wi-Fi Direct. Android 17+ additionally requires
     * local-network access for the Wi-Fi Direct TCP socket.
     */
    fun missingStartupRuntimePermissions(context: Context): List<String> =
        startupRuntimePermissionNames(Build.VERSION.SDK_INT)
            .filter { !isGranted(context, it) }

    fun missingWifiDirectPermissions(context: Context): List<String> =
        wifiDirectRuntimePermissionNames(Build.VERSION.SDK_INT)
            .filter { !isGranted(context, it) }

    fun missingBluetoothPermissions(context: Context, forDiscovery: Boolean): List<String> =
        bluetoothRuntimePermissionNames(Build.VERSION.SDK_INT, forDiscovery)
            .filter { !isGranted(context, it) }

    /** Runtime permission needed only when asking Android to make this phone discoverable. */
    fun missingBluetoothAdvertisePermission(context: Context): List<String> =
        if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_ADVERTISE).filter { !isGranted(context, it) }
        } else emptyList()

    fun missingMicrophonePermission(context: Context): List<String> =
        listOf(Manifest.permission.RECORD_AUDIO).filter { !isGranted(context, it) }

    /** Public Downloads needs this runtime grant only on Android 8 and 9. */
    fun missingLegacyDownloadsPermission(context: Context): List<String> =
        if (Build.VERSION.SDK_INT in 26..28) {
            listOf(Manifest.permission.WRITE_EXTERNAL_STORAGE).filter { !isGranted(context, it) }
        } else emptyList()

    /**
     * Local-network access (API 37+ only). Required before opening any
     * Wi-Fi Direct TCP socket when targeting API 37 — without it the
     * platform silently blocks connections to P2P group addresses.
     */
    fun missingLocalNetworkPermission(context: Context): List<String> =
        if (Build.VERSION.SDK_INT >= LOCAL_NETWORK_SDK) {
            listOf(Manifest.permission.ACCESS_LOCAL_NETWORK)
                .filter { !isGranted(context, it) }
        } else emptyList()

    /**
     * Everything Wi-Fi Direct needs for a full connect: discovery
     * permissions plus local-network access on API 37+.
     */
    fun missingWifiDirectConnectPermissions(context: Context): List<String> =
        (missingWifiDirectPermissions(context) + missingLocalNetworkPermission(context))
            .distinct()

    /** Optional permission for incoming file-offer notifications. */
    fun missingNotificationPermission(context: Context): List<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            listOf(Manifest.permission.POST_NOTIFICATIONS).filter { !isGranted(context, it) }
        } else emptyList()

    fun isGranted(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) ==
            PackageManager.PERMISSION_GRANTED
}
