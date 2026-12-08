/*
 * Copyright © 2017-2025 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package com.wireguard.android.model

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import androidx.annotation.RequiresApi
import com.wireguard.android.Application
import com.wireguard.android.R
import com.wireguard.android.backend.Tunnel
import com.wireguard.android.util.ErrorMessages
import com.wireguard.android.util.applicationScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Brings tunnels that have on-demand enabled up and down as the device moves between networks.
 *
 * While the process runs, a network callback follows the networks with internet access. As the
 * process may be killed whenever no tunnel is up, the system is also asked, after each evaluation
 * of the rules, to wake it with a one-shot broadcast when a kind of network appears that is not
 * there now: Wi-Fi, or mobile data, Ethernet or Bluetooth tethering. Nothing is registered while
 * no tunnel has on-demand enabled.
 */
class OnDemandMonitor(private val manager: TunnelManager) {
    private val context: Context = Application.get()
    private val connectivityManager = context.getSystemService(ConnectivityManager::class.java)!!
    private val handler = Handler(Looper.getMainLooper())
    private val connections = LinkedHashMap<Network, OnDemandRules.Connection>()
    private var callback: Callback? = null
    private var callbackIncludesLocationInfo = false
    private val evaluationMutex = Mutex()
    private var debounceJob: Job? = null
    private var nextEvaluation = CompletableDeferred<Unit>()
    private val armedSlots = HashMap<WakeUp, Int>()
    private val lastWokenSlots = HashMap<WakeUp, Int>()
    private val suppressedWakeUps = HashSet<WakeUp>()
    private var lastErrorMessage: String? = null
    private var lastErrorTime = 0L

    private enum class WakeUp(val transports: IntArray) {
        WIFI(intArrayOf(NetworkCapabilities.TRANSPORT_WIFI)),
        OTHER(
            intArrayOf(
                NetworkCapabilities.TRANSPORT_CELLULAR,
                NetworkCapabilities.TRANSPORT_ETHERNET,
                NetworkCapabilities.TRANSPORT_BLUETOOTH
            )
        );

        fun matches(connection: OnDemandRules.Connection) = connection.isWifi == (this == WIFI)
    }

    /**
     * Starts or stops following networks, depending on whether any tunnel has on-demand enabled,
     * and schedules an evaluation of the rules. Must be called whenever on-demand settings change.
     *
     * @return A [Deferred] that completes once the rules have been evaluated.
     */
    suspend fun update(): Deferred<Unit> {
        val tunnels = manager.getTunnels().filter { it.isOnDemandEnabled }
        if (tunnels.isEmpty()) {
            stop()
            return CompletableDeferred(Unit)
        }
        registerCallback(tunnels.any { it.onDemandRules.usesSsids })
        return scheduleEvaluation()
    }

    /**
     * Follows networks anew, so that the name of the connected Wi-Fi network is reported again
     * after the location permission has been granted.
     */
    suspend fun refresh() {
        unregisterCallback()
        update()
    }

    /**
     * Runs [block] on the main thread once no evaluation is in progress, and keeps evaluations
     * from starting until it is done, so that the user and on-demand don't change the state of
     * tunnels at the same time.
     */
    suspend fun <T> whileNotEvaluating(block: suspend () -> T): T = withContext(Dispatchers.Main.immediate) {
        evaluationMutex.withLock { block() }
    }

    /** Whether on-demand is paused because this app is the Always-on VPN. */
    suspend fun isPaused(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q)
            return false
        return try {
            Application.getBackend().isAlwaysOn
        } catch (_: Throwable) {
            false
        }
    }

    private fun stop() {
        debounceJob?.cancel()
        // Nothing is left to evaluate.
        nextEvaluation.complete(Unit)
        nextEvaluation = CompletableDeferred()
        unregisterCallback()
        // Wake-ups that are not known to be armed were disarmed when on-demand was last disabled.
        for (wakeUp in WakeUp.entries)
            if (armedSlots[wakeUp].let { it != null && it != NO_SLOT })
                disarm(wakeUp)
    }

    private fun registerCallback(includeLocationInfo: Boolean) {
        if (callback != null && callbackIncludesLocationInfo == includeLocationInfo)
            return
        unregisterCallback()
        val callback = if (includeLocationInfo && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            Callback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO)
        else
            Callback()
        try {
            connectivityManager.registerNetworkCallback(networkRequest(WakeUp.entries), callback)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to follow networks", e)
            return
        }
        this.callback = callback
        callbackIncludesLocationInfo = includeLocationInfo
    }

    private fun unregisterCallback() {
        val callback = callback ?: return
        this.callback = null
        connections.clear()
        try {
            connectivityManager.unregisterNetworkCallback(callback)
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to stop following networks", e)
        }
    }

    private fun onConnectionChanged(network: Network, connection: OnDemandRules.Connection?) {
        val previous = if (connection == null) connections.remove(network) else connections.put(network, connection)
        if (connection == previous)
            return
        if (connection != null)
            suppressedWakeUps.removeAll { it.matches(connection) }
        scheduleEvaluation()
    }

    /**
     * Evaluates the rules after a short delay, so that rapid changes are handled at once and the
     * networks known when the callback was registered have been reported.
     */
    private fun scheduleEvaluation(): Deferred<Unit> {
        val evaluation = nextEvaluation
        debounceJob?.cancel()
        debounceJob = applicationScope.launch {
            delay(EVALUATION_DELAY_MS)
            nextEvaluation = CompletableDeferred()
            // Not a child of debounceJob, so that it isn't cancelled by later changes.
            applicationScope.launch {
                try {
                    evaluationMutex.withLock { evaluate() }
                } catch (e: Throwable) {
                    Log.e(TAG, Log.getStackTraceString(e))
                } finally {
                    evaluation.complete(Unit)
                }
            }
        }
        return evaluation
    }

    private suspend fun evaluate() {
        if (callback == null)
            return
        val tunnels = manager.getTunnels().filter { it.isOnDemandEnabled }
        if (tunnels.isEmpty())
            return
        val connections = connections.values.toList()
        if (isPaused()) {
            Log.i(TAG, "Not applying on-demand rules while WireGuard is the Always-on VPN")
        } else {
            val network = currentNetwork(connections, tunnels.any { it.onDemandRules.usesSsids })
            for (tunnel in tunnels) {
                if (!tunnel.isOnDemandEnabled)
                    continue
                val state = tunnel.onDemandRules.desiredState(network) ?: continue
                if (state == tunnel.state)
                    continue
                // The SSID is not logged, as logs are shared in bug reports.
                Log.i(TAG, "Bringing tunnel ${tunnel.name} $state on ${describe(network)}")
                try {
                    manager.setTunnelState(tunnel, state)
                } catch (e: Throwable) {
                    Log.e(TAG, Log.getStackTraceString(e))
                    showError(state, e)
                }
            }
        }
        armWakeUps(connections)
    }

    private fun currentNetwork(connections: Collection<OnDemandRules.Connection>, needsSsid: Boolean): OnDemandRules.Network {
        val network = OnDemandRules.networkOf(connections)
        // Before Android 12, the network callback does not report the SSID.
        if (network is OnDemandRules.Network.Wifi && network.ssid == null && needsSsid && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            val ssid = context.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid
            return OnDemandRules.Network.Wifi(OnDemandRules.ssidFromWifiInfo(ssid))
        }
        return network
    }

    private fun describe(network: OnDemandRules.Network) = when (network) {
        is OnDemandRules.Network.None -> "no network"
        is OnDemandRules.Network.Other -> "mobile data or other non-Wi-Fi network"
        is OnDemandRules.Network.Wifi -> if (network.ssid == null) "Wi-Fi with unknown SSID" else "Wi-Fi"
    }

    private fun showError(state: Tunnel.State, e: Throwable) {
        val message = context.getString(if (state == Tunnel.State.UP) R.string.error_up else R.string.error_down, ErrorMessages[e])
        val now = SystemClock.elapsedRealtime()
        if (message == lastErrorMessage && now - lastErrorTime < ERROR_INTERVAL_MS)
            return
        lastErrorMessage = message
        lastErrorTime = now
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }

    /**
     * Asks to be woken up when a kind of network appears that is not there now. Kinds of networks
     * that are there are not armed, as their wake-up would be sent right away.
     */
    private fun armWakeUps(connections: Collection<OnDemandRules.Connection>) {
        for (wakeUp in WakeUp.entries) {
            if (connections.any { wakeUp.matches(it) } || wakeUp in suppressedWakeUps)
                disarm(wakeUp)
            else
                arm(wakeUp)
        }
    }

    /**
     * Registers a one-shot wake-up. The system releases a wake-up a few seconds after sending it,
     * and with it any request registered anew with the same PendingIntent in the meantime, so
     * each kind of wake-up alternates between two PendingIntents.
     */
    private fun arm(wakeUp: WakeUp) {
        val slot = if (lastWokenSlots[wakeUp] == 0) 1 else 0
        if (armedSlots[wakeUp] == slot)
            return
        try {
            connectivityManager.registerNetworkCallback(networkRequest(listOf(wakeUp)), wakeUpIntent(wakeUp, slot))
            connectivityManager.unregisterNetworkCallback(wakeUpIntent(wakeUp, 1 - slot))
            armedSlots[wakeUp] = slot
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to register wake-up", e)
            armedSlots.remove(wakeUp)
        }
    }

    private fun disarm(wakeUp: WakeUp) {
        try {
            for (slot in 0..1)
                connectivityManager.unregisterNetworkCallback(wakeUpIntent(wakeUp, slot))
            armedSlots[wakeUp] = NO_SLOT
        } catch (e: RuntimeException) {
            Log.e(TAG, "Unable to unregister wake-up", e)
            armedSlots.remove(wakeUp)
        }
    }

    private suspend fun onWakeUp(wakeUp: WakeUp, slot: Int) {
        Log.i(TAG, "Woken up by ${wakeUp.name.lowercase()} network")
        lastWokenSlots[wakeUp] = slot
        if (armedSlots[wakeUp] == slot)
            armedSlots.remove(wakeUp)
        // If no such network is seen by the callback, the wake-up must not be armed again, or it
        // would be sent again right away. This happens before Android 9, where wake-ups also
        // match networks in the background.
        if (connections.values.none { wakeUp.matches(it) })
            suppressedWakeUps.add(wakeUp)
        if (manager.getTunnels().none { it.isOnDemandEnabled }) {
            // Left over from a tunnel whose on-demand was disabled while the process was dying.
            for (w in WakeUp.entries)
                disarm(w)
            return
        }
        update().await()
    }

    private fun wakeUpIntent(wakeUp: WakeUp, slot: Int): PendingIntent {
        val uri = Uri.Builder().scheme(context.packageName).authority("on-demand")
            .appendPath(wakeUp.name.lowercase()).appendPath(slot.toString()).build()
        val intent = Intent(context, WakeReceiver::class.java).setData(uri)
        return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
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
            val connection = connectionOf(networkCapabilities)
            handler.post {
                if (callback === this)
                    onConnectionChanged(network, connection)
            }
        }

        override fun onLost(network: Network) {
            handler.post {
                if (callback === this)
                    onConnectionChanged(network, null)
            }
        }
    }

    class WakeReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val segments = intent.data?.pathSegments ?: return
            val wakeUp = WakeUp.entries.firstOrNull { it.name.lowercase() == segments.getOrNull(0) } ?: return
            val slot = segments.getOrNull(1)?.toIntOrNull() ?: return
            val pendingResult = goAsync()
            applicationScope.launch {
                try {
                    withTimeoutOrNull(WAKE_UP_TIMEOUT_MS) {
                        Application.getTunnelManager().onDemandMonitor.onWakeUp(wakeUp, slot)
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, Log.getStackTraceString(e))
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }

    companion object {
        private const val TAG = "WireGuard/OnDemandMonitor"
        private const val EVALUATION_DELAY_MS = 1000L
        private const val ERROR_INTERVAL_MS = 60 * 1000L
        private const val WAKE_UP_TIMEOUT_MS = 30 * 1000L
        private const val NO_SLOT = -1

        /**
         * Requests networks with internet access that are not VPNs and, since Android 9, are in
         * the foreground, i.e. usable by apps, as opposed to mobile data kept up in the
         * background while Wi-Fi is connected.
         */
        private fun networkRequest(wakeUps: Collection<WakeUp>): NetworkRequest {
            val builder = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                builder.addCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND)
            for (wakeUp in wakeUps)
                for (transport in wakeUp.transports)
                    builder.addTransportType(transport)
            return builder.build()
        }

        private fun connectionOf(networkCapabilities: NetworkCapabilities): OnDemandRules.Connection? {
            if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                    (networkCapabilities.transportInfo as? WifiInfo)?.ssid
                else
                    null
                return OnDemandRules.Connection(true, OnDemandRules.ssidFromWifiInfo(ssid))
            }
            if (WakeUp.OTHER.transports.any { networkCapabilities.hasTransport(it) })
                return OnDemandRules.Connection(false)
            return null
        }
    }
}
