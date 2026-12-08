/*
 * Copyright © 2017-2025 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package com.wireguard.android.model

import com.wireguard.android.backend.Tunnel
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale

/**
 * Rules that bring a tunnel up or down automatically, depending on the network the device uses,
 * like on-demand activation in the WireGuard apps for iOS and macOS.
 */
data class OnDemandRules(
    val mobileData: Boolean = false,
    val wifi: Boolean = false,
    val ssidMode: SsidMode = SsidMode.ANY,
    val ssids: List<String> = emptyList()
) {
    enum class SsidMode { ANY, ONLY, EXCEPT }

    /** Whether there is no rule at all, in which case on-demand cannot be enabled. */
    val isEmpty
        get() = !mobileData && !wifi

    /** Whether applying these rules requires knowing the name of the connected Wi-Fi network. */
    val usesSsids
        get() = wifi && ssidMode != SsidMode.ANY && ssids.isNotEmpty()

    /**
     * Returns these rules in the form they are stored in: SSIDs trimmed, without blank or
     * duplicate names, and an empty list of SSIDs turned into "any SSID", as in the iOS app.
     */
    fun normalized(): OnDemandRules {
        val ssids = if (wifi && ssidMode != SsidMode.ANY)
            ssids.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        else
            emptyList()
        return OnDemandRules(mobileData, wifi, if (ssids.isEmpty()) SsidMode.ANY else ssidMode, ssids)
    }

    /**
     * Returns the state a tunnel with these rules should be in on the given network, or null if
     * it should be left as it is. A Wi-Fi network whose name is unknown never matches a list of
     * SSIDs.
     */
    fun desiredState(network: Network): Tunnel.State? = when (network) {
        is Network.None -> null
        is Network.Other -> if (mobileData) Tunnel.State.UP else Tunnel.State.DOWN
        is Network.Wifi -> if (wifi && matchesSsid(network.ssid)) Tunnel.State.UP else Tunnel.State.DOWN
    }

    /** Returns these rules as a JSON object, the form they are stored in. */
    fun toJson(): String = JSONObject()
        .put(JSON_MOBILE_DATA, mobileData)
        .put(JSON_WIFI, wifi)
        .put(JSON_SSID_MODE, ssidMode.name.lowercase(Locale.ROOT))
        .put(JSON_SSIDS, JSONArray(ssids))
        .toString()

    private fun matchesSsid(ssid: String?) = when (ssidMode) {
        SsidMode.ANY -> true
        SsidMode.ONLY -> ssid != null && ssid in ssids
        SsidMode.EXCEPT -> ssid == null || ssid !in ssids
    }

    /** The kind of network the device uses, as far as the rules are concerned. */
    sealed class Network {
        /** No network with internet access. */
        object None : Network()

        /** Mobile data, Ethernet or Bluetooth tethering, but no Wi-Fi. */
        object Other : Network()

        /** Wi-Fi, with its name if it is known. */
        data class Wifi(val ssid: String?) : Network()
    }

    /** A network with internet access that is not a VPN. */
    data class Connection(val isWifi: Boolean, val ssid: String? = null)

    companion object {
        private const val JSON_MOBILE_DATA = "mobile_data"
        private const val JSON_WIFI = "wifi"
        private const val JSON_SSID_MODE = "ssids_mode"
        private const val JSON_SSIDS = "ssids"

        /**
         * Parses rules stored by [toJson]. Unknown keys are ignored, so that more can be added
         * later, but rules that cannot be understood are rejected by returning null.
         */
        fun fromJson(json: String): OnDemandRules? = try {
            val obj = JSONObject(json)
            val ssidMode = obj.optString(JSON_SSID_MODE, SsidMode.ANY.name.lowercase(Locale.ROOT))
            val ssids = obj.optJSONArray(JSON_SSIDS)
            OnDemandRules(
                obj.optBoolean(JSON_MOBILE_DATA),
                obj.optBoolean(JSON_WIFI),
                SsidMode.entries.first { it.name.lowercase(Locale.ROOT) == ssidMode },
                if (ssids == null) emptyList() else List(ssids.length()) { ssids.getString(it) }
            ).normalized()
        } catch (_: JSONException) {
            null
        } catch (_: NoSuchElementException) {
            null
        }

        /**
         * Returns the kind of network the device uses, given its connections. Wi-Fi takes
         * precedence, because the system prefers it, and a Wi-Fi connection whose name is known
         * takes precedence over one whose name is not.
         */
        fun networkOf(connections: Collection<Connection>): Network {
            val wifi = connections.filter { it.isWifi }
            return when {
                wifi.isNotEmpty() -> Network.Wifi((wifi.firstOrNull { it.ssid != null } ?: wifi.first()).ssid)
                connections.isNotEmpty() -> Network.Other
                else -> Network.None
            }
        }

        /** Splits text with one SSID per line into a list of SSIDs, without blank lines. */
        fun parseSsids(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

        /**
         * Returns the name of a Wi-Fi network as reported by `WifiInfo.getSSID()`, which
         * quotes names that are valid UTF-8, or null if the system did not reveal it.
         */
        fun ssidFromWifiInfo(ssid: String?): String? {
            if (ssid == null || ssid == UNKNOWN_SSID)
                return null
            if (ssid.length >= 2 && ssid.startsWith('"') && ssid.endsWith('"'))
                return ssid.substring(1, ssid.length - 1).ifEmpty { null }
            return ssid.ifEmpty { null }
        }

        /** Same as `WifiManager.UNKNOWN_SSID`. */
        private const val UNKNOWN_SSID = "<unknown ssid>"
    }
}
