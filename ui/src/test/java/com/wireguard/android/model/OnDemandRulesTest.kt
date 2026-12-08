/*
 * Copyright © 2017-2025 WireGuard LLC. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package com.wireguard.android.model

import com.wireguard.android.backend.Tunnel
import com.wireguard.android.model.OnDemandRules.Connection
import com.wireguard.android.model.OnDemandRules.Network
import com.wireguard.android.model.OnDemandRules.SsidMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OnDemandRulesTest {
    private val up = Tunnel.State.UP
    private val down = Tunnel.State.DOWN

    private val mobileOnly = OnDemandRules(mobileData = true)
    private val wifiOnly = OnDemandRules(wifi = true)
    private val both = OnDemandRules(mobileData = true, wifi = true)

    private fun OnDemandRules.with(mode: SsidMode, vararg ssids: String) = copy(ssidMode = mode, ssids = ssids.toList())

    private fun assertStates(network: Network, mobileOnly: Tunnel.State?, wifiOnly: Tunnel.State?, both: Tunnel.State?, mode: SsidMode = SsidMode.ANY) {
        assertEquals("mobile data only on $network", mobileOnly, this.mobileOnly.with(mode, "Home").normalized().desiredState(network))
        assertEquals("Wi-Fi only on $network", wifiOnly, this.wifiOnly.with(mode, "Home").desiredState(network))
        assertEquals("Wi-Fi and mobile data on $network", both, this.both.with(mode, "Home").desiredState(network))
    }

    @Test
    fun no_network_leaves_tunnel_alone() {
        for (mode in SsidMode.entries)
            assertStates(Network.None, null, null, null, mode)
    }

    @Test
    fun other_network_follows_mobile_data_rule() {
        for (mode in SsidMode.entries)
            assertStates(Network.Other, up, down, up, mode)
    }

    @Test
    fun any_ssid() {
        assertStates(Network.Wifi("Home"), down, up, up)
        assertStates(Network.Wifi(null), down, up, up)
    }

    @Test
    fun only_these_ssids() {
        assertStates(Network.Wifi("Home"), down, up, up, SsidMode.ONLY)
        assertStates(Network.Wifi("Cafe"), down, down, down, SsidMode.ONLY)
        assertStates(Network.Wifi(null), down, down, down, SsidMode.ONLY)
    }

    @Test
    fun except_these_ssids() {
        assertStates(Network.Wifi("Home"), down, down, down, SsidMode.EXCEPT)
        assertStates(Network.Wifi("Cafe"), down, up, up, SsidMode.EXCEPT)
        assertStates(Network.Wifi(null), down, up, up, SsidMode.EXCEPT)
    }

    @Test
    fun ssids_are_case_sensitive() {
        assertEquals(down, both.with(SsidMode.EXCEPT, "Home").desiredState(Network.Wifi("Home")))
        assertEquals(up, both.with(SsidMode.EXCEPT, "Home").desiredState(Network.Wifi("home")))
    }

    @Test
    fun empty_rules() {
        assertTrue(OnDemandRules().isEmpty)
        assertFalse(mobileOnly.isEmpty)
        assertFalse(wifiOnly.isEmpty)
        assertFalse(wifiOnly.with(SsidMode.EXCEPT, "Home").normalized().copy(wifi = false).usesSsids)
    }

    @Test
    fun normalization_cleans_ssids() {
        assertEquals(
            both.with(SsidMode.EXCEPT, "Home", "Home 5G"),
            both.with(SsidMode.EXCEPT, " Home", "", "Home 5G", "   ", "Home ").normalized()
        )
    }

    @Test
    fun normalization_turns_empty_list_into_any_ssid() {
        assertEquals(wifiOnly, wifiOnly.with(SsidMode.ONLY).normalized())
        assertEquals(wifiOnly, wifiOnly.with(SsidMode.EXCEPT, " ", "").normalized())
        assertEquals(wifiOnly, wifiOnly.with(SsidMode.ANY, "Home").normalized())
        assertFalse(wifiOnly.with(SsidMode.ONLY).normalized().usesSsids)
        assertTrue(wifiOnly.with(SsidMode.ONLY, "Home").normalized().usesSsids)
    }

    @Test
    fun normalization_drops_ssids_without_wifi_rule() {
        assertEquals(mobileOnly, mobileOnly.with(SsidMode.EXCEPT, "Home").normalized())
    }

    @Test
    fun wifi_takes_precedence() {
        assertEquals(Network.None, OnDemandRules.networkOf(emptyList()))
        assertEquals(Network.Other, OnDemandRules.networkOf(listOf(Connection(false))))
        assertEquals(Network.Wifi("Home"), OnDemandRules.networkOf(listOf(Connection(false), Connection(true, "Home"))))
        assertEquals(Network.Wifi(null), OnDemandRules.networkOf(listOf(Connection(true), Connection(false))))
    }

    @Test
    fun known_ssid_takes_precedence() {
        assertEquals(Network.Wifi("Home"), OnDemandRules.networkOf(listOf(Connection(true), Connection(true, "Home"))))
        assertEquals(Network.Wifi("Home"), OnDemandRules.networkOf(listOf(Connection(true, "Home"), Connection(true, "Cafe"))))
    }

    @Test
    fun parse_ssids() {
        assertEquals(listOf("Home", "Home 5G", "Home"), OnDemandRules.parseSsids("Home\n\n  Home 5G \r\nHome\n"))
        assertEquals(emptyList<String>(), OnDemandRules.parseSsids(""))
    }

    @Test
    fun ssid_from_wifi_info() {
        assertEquals("Home", OnDemandRules.ssidFromWifiInfo("\"Home\""))
        assertEquals("486f6d65", OnDemandRules.ssidFromWifiInfo("486f6d65"))
        assertNull(OnDemandRules.ssidFromWifiInfo("<unknown ssid>"))
        assertNull(OnDemandRules.ssidFromWifiInfo(null))
        assertNull(OnDemandRules.ssidFromWifiInfo(""))
        assertNull(OnDemandRules.ssidFromWifiInfo("\"\""))
    }
}
