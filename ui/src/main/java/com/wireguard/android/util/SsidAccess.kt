/*
 * Copyright © 2017-2025 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package com.wireguard.android.util

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.wireguard.android.Application
import com.wireguard.android.BuildConfig
import com.wireguard.android.R
import com.wireguard.android.model.OnDemandRules

/**
 * Whether the app can know the name (SSID) of the connected Wi-Fi network, which Android only
 * reveals to apps that have location permission since Android 8.1, and only while location is
 * turned on. On-demand rules for specific SSIDs need it, even while the app is in the background.
 */
object SsidAccess {
    enum class Status {
        GRANTED,
        NEEDS_LOCATION_PERMISSION,
        NEEDS_PRECISE_LOCATION,
        NEEDS_BACKGROUND_LOCATION,
        LOCATION_OFF
    }

    /**
     * Whether this build offers rules for specific SSIDs at all. The googleplay build does not, as
     * Google Play only allows background location access with an approved declaration, and does
     * not declare the location permissions.
     */
    @JvmField
    val isAvailable = BuildConfig.BUILD_TYPE != "googleplay"

    private var lastStatus: Status? = null

    /** The permissions to request first; background location must be requested on its own. */
    val foregroundPermissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        else
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    fun status(context: Context): Status {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1)
            return Status.GRANTED
        val fine = isGranted(context, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = isGranted(context, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            if (!fine && !coarse)
                return Status.NEEDS_LOCATION_PERMISSION
        } else {
            if (!fine)
                return if (coarse && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Status.NEEDS_PRECISE_LOCATION else Status.NEEDS_LOCATION_PERMISSION
            if (!isGranted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                return Status.NEEDS_BACKGROUND_LOCATION
        }
        val locationManager = context.getSystemService(LocationManager::class.java)
        if (locationManager != null && !LocationManagerCompat.isLocationEnabled(locationManager))
            return Status.LOCATION_OFF
        return Status.GRANTED
    }

    /**
     * Same as [status], but when access has been granted since the last check, also makes
     * on-demand follow networks anew, so that it learns the SSID.
     */
    suspend fun check(context: Context): Status {
        val status = status(context)
        val previousStatus = lastStatus
        lastStatus = status
        if (status == Status.GRANTED && previousStatus != null && previousStatus != Status.GRANTED)
            Application.getTunnelManager().onDemandMonitor.refresh()
        return status
    }

    /** Explains what is missing, or returns 0 if nothing is. */
    @StringRes
    fun warning(status: Status) = when (status) {
        Status.GRANTED -> 0
        Status.NEEDS_LOCATION_PERMISSION -> R.string.on_demand_needs_location_permission
        Status.NEEDS_PRECISE_LOCATION -> R.string.on_demand_needs_precise_location
        Status.NEEDS_BACKGROUND_LOCATION -> R.string.on_demand_needs_background_location
        Status.LOCATION_OFF -> R.string.on_demand_location_off
    }

    /** Names the action that grants what is missing. */
    @StringRes
    fun action(status: Status) = if (status == Status.LOCATION_OFF) R.string.settings else R.string.on_demand_grant

    private fun isGranted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}

/**
 * Asks for what [SsidAccess] reports as missing on behalf of a fragment, explaining why first.
 * Must be created when the fragment is, as it registers for activity results.
 */
class SsidAccessRequester(private val fragment: Fragment, private val onResult: () -> Unit) {
    private val locationPermissionLauncher =
        fragment.registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onLocationPermissionResult() }
    private val backgroundLocationPermissionLauncher =
        fragment.registerForActivityResult(ActivityResultContracts.RequestPermission()) { onResult() }

    fun request() {
        val context = fragment.context ?: return
        when (SsidAccess.status(context)) {
            SsidAccess.Status.GRANTED -> return
            SsidAccess.Status.LOCATION_OFF -> startSettingsActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            SsidAccess.Status.NEEDS_LOCATION_PERMISSION, SsidAccess.Status.NEEDS_PRECISE_LOCATION ->
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.on_demand_location_title)
                    .setMessage(R.string.on_demand_location_rationale)
                    .setPositiveButton(R.string.on_demand_continue) { _, _ ->
                        locationPermissionLauncher.launch(SsidAccess.foregroundPermissions)
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()

            SsidAccess.Status.NEEDS_BACKGROUND_LOCATION ->
                MaterialAlertDialogBuilder(context)
                    .setTitle(R.string.on_demand_background_location_title)
                    .setMessage(R.string.on_demand_background_location_rationale)
                    .setPositiveButton(R.string.on_demand_continue) { _, _ ->
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                            backgroundLocationPermissionLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
        }
    }

    private fun onLocationPermissionResult() {
        val context = fragment.context ?: return
        when (val status = SsidAccess.status(context)) {
            // Background location can only be requested once foreground location is granted.
            SsidAccess.Status.NEEDS_BACKGROUND_LOCATION -> request()
            SsidAccess.Status.NEEDS_LOCATION_PERMISSION, SsidAccess.Status.NEEDS_PRECISE_LOCATION -> {
                // Android no longer asks once permission has been denied for good.
                val view = fragment.view
                if (view != null && !fragment.shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION))
                    Snackbar.make(view, SsidAccess.warning(status), Snackbar.LENGTH_LONG)
                        .setAction(R.string.settings) {
                            startSettingsActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                        }
                        .show()
            }

            else -> {}
        }
        onResult()
    }

    private fun startSettingsActivity(intent: Intent) {
        try {
            fragment.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Log.e(TAG, "Unable to open settings", e)
        }
    }

    companion object {
        private const val TAG = "WireGuard/SsidAccessRequester"
    }
}

/**
 * Reports the SSID of the connected Wi-Fi network, or null if there is none or it is unknown,
 * while started.
 */
class ConnectedSsidObserver(context: Context, private val onChanged: (String?) -> Unit) {
    private val context = context.applicationContext
    private val connectivityManager = this.context.getSystemService(ConnectivityManager::class.java)!!
    private val handler = Handler(Looper.getMainLooper())
    private var callback: Callback? = null

    fun start() {
        if (callback != null)
            return
        val callback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            Callback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
        else
            Callback()
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        try {
            connectivityManager.registerNetworkCallback(request, callback)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to follow Wi-Fi networks", e)
            return
        }
        this.callback = callback
    }

    fun stop() {
        val callback = callback ?: return
        this.callback = null
        try {
            connectivityManager.unregisterNetworkCallback(callback)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to stop following Wi-Fi networks", e)
        }
    }

    private inner class Callback : ConnectivityManager.NetworkCallback {
        constructor() : super()

        @RequiresApi(Build.VERSION_CODES.S)
        constructor(flags: Int) : super(flags)

        override fun onAvailable(network: Network) {
            // Since Android 8, onCapabilitiesChanged() always follows.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O)
                connectivityManager.getNetworkCapabilities(network)?.let { onCapabilitiesChanged(network, it) }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (networkCapabilities.transportInfo as? WifiInfo)?.ssid
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid
            }
            post(OnDemandRules.ssidFromWifiInfo(ssid))
        }

        override fun onLost(network: Network) = post(null)

        private fun post(ssid: String?) {
            handler.post {
                if (callback === this)
                    onChanged(ssid)
            }
        }
    }

    companion object {
        private const val TAG = "WireGuard/ConnectedSsidObserver"
    }
}
