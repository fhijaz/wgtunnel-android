package com.zaneschepke.wireguardautotunnel.service.autotunnel

import com.wgtunnel.backend.autotunnel.AutoTunnelNetworkType
import com.zaneschepke.networkmonitor.ActiveNetwork
import com.zaneschepke.wireguardautotunnel.domain.model.AutoTunnelSettings
import com.zaneschepke.wireguardautotunnel.domain.state.AutoTunnelState
import com.zaneschepke.wireguardautotunnel.domain.state.NetworkState
import com.zaneschepke.wireguardautotunnel.util.extensions.debounceFalling
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BluetoothCarTest {

    @Test
    fun `bluetooth needs the selected car, exactly as before`() {
        assertFalse(bluetoothSuppressionActive(false, bluetoothConnected = true))
        assertFalse(bluetoothSuppressionActive(false, bluetoothConnected = false))
        assertTrue(bluetoothSuppressionActive(true, bluetoothConnected = true))
        assertFalse(bluetoothSuppressionActive(true, bluetoothConnected = false))
    }

    @Test
    fun `projection alone suppresses with no car selected`() = runBlocking {
        // The field log: no selection, no Bluetooth permission, projection began, and the tunnel
        // was started about eight seconds later, which killed projection
        val bluetooth = MutableStateFlow(bluetoothSuppressionActive(false, true))
        val projecting = MutableStateFlow(false)
        val seen = mutableListOf<TunnelSuppression>()
        val job = launch {
            tunnelSuppressionFlow(bluetooth, projecting, 60.milliseconds, 180.milliseconds)
                .collect { seen += it }
        }
        delay(30)
        assertFalse(seen.last().active)
        projecting.value = true
        delay(30)
        // Immediate, not settled or debounced on the way up
        assertTrue(seen.last().active)
        assertTrue(seen.last().projection)
        assertFalse(seen.last().bluetooth)

        // And that snapshot blocks a start: trusted network, no stop delay, on cellular
        val snapshot =
            AutoTunnelState(
                    networkState =
                        NetworkState(activeNetwork = ActiveNetwork.Cellular(network = null)),
                    settings = AutoTunnelSettings(wifiStopDelaySec = 30),
                    confirmedHasUsableNetwork = true,
                    carSuppression = seen.last().active,
                )
                .toCore()
        assertEquals(AutoTunnelNetworkType.WIFI, snapshot.network.type)
        assertEquals(listOf(snapshot.network.ssid), snapshot.policy.trustedNetworkSsids)
        assertEquals(0.seconds, snapshot.policy.wifiStopDelay)
        job.cancel()
    }

    @Test
    fun `projection grace outlasts bluetooth grace, then releases`() = runBlocking {
        val bluetooth = MutableStateFlow(false)
        val projecting = MutableStateFlow(false)
        val seen = mutableListOf<TunnelSuppression>()
        val job = launch {
            tunnelSuppressionFlow(bluetooth, projecting, 60.milliseconds, 240.milliseconds)
                .collect { seen += it }
        }
        delay(30)
        bluetooth.value = true
        projecting.value = true
        delay(30)
        assertTrue(seen.last().active)
        bluetooth.value = false
        projecting.value = false
        delay(120)
        // Bluetooth grace has run out, projection grace still holds for a car retry
        assertFalse(seen.last().bluetooth)
        assertTrue(seen.last().projection)
        assertTrue(seen.last().active)
        delay(300)
        assertFalse(seen.last().active)
        job.cancel()
    }

    @Test
    fun `bluetooth alone still suppresses and releases on its own grace`() = runBlocking {
        val bluetooth = MutableStateFlow(false)
        val projecting = MutableStateFlow(false)
        val seen = mutableListOf<TunnelSuppression>()
        val job = launch {
            tunnelSuppressionFlow(bluetooth, projecting, 60.milliseconds, 240.milliseconds)
                .collect { seen += it }
        }
        delay(30)
        bluetooth.value = true
        delay(30)
        assertTrue(seen.last().active)
        assertFalse(seen.last().projection)
        bluetooth.value = false
        delay(150)
        assertFalse(seen.last().active)
        job.cancel()
    }

    @Test
    fun `grace holds suppression after both end, then releases`() = runBlocking {
        val source = MutableStateFlow(false)
        val seen = mutableListOf<Boolean>()
        val job = launch { source.debounceFalling(120.milliseconds).distinctUntilChanged().collect { seen += it } }
        delay(30)
        source.value = true
        delay(30)
        source.value = false
        delay(60)
        // Still inside the grace
        assertEquals(listOf(false, true), seen)
        // A retry inside the grace must not restart tunnels
        source.value = true
        delay(200)
        assertEquals(listOf(false, true), seen)
        source.value = false
        delay(250)
        assertEquals(listOf(false, true, false), seen)
        job.cancel()
    }

    @Test
    fun `suppression reaches the core as trusted wifi with no stop delay`() {
        val state =
            AutoTunnelState(
                networkState =
                    NetworkState(activeNetwork = ActiveNetwork.Cellular(network = null)),
                settings =
                    AutoTunnelSettings(
                        trustedNetworkSSIDs = listOf("Home", "!*"),
                        isWildcardsEnabled = true,
                        wifiStopDelaySec = 30,
                    ),
                confirmedHasUsableNetwork = false,
                carSuppression = true,
            )

        val snapshot = state.toCore()
        assertEquals(AutoTunnelNetworkType.WIFI, snapshot.network.type)
        assertEquals(CAR_POLICY_SSID, snapshot.network.ssid)
        assertTrue(snapshot.network.hasUsableNetwork)
        assertFalse(snapshot.network.captivePortal)
        // Only the sentinel is trusted, so a wildcard exclusion cannot block the car
        assertEquals(listOf(CAR_POLICY_SSID), snapshot.policy.trustedNetworkSsids)
        assertEquals(0.seconds, snapshot.policy.wifiStopDelay)
    }

    @Test
    fun `without suppression the snapshot is exactly as before`() {
        val settings =
            AutoTunnelSettings(trustedNetworkSSIDs = listOf("Home"), wifiStopDelaySec = 30)
        val state =
            AutoTunnelState(
                networkState =
                    NetworkState(activeNetwork = ActiveNetwork.Cellular(network = null)),
                settings = settings,
                confirmedHasUsableNetwork = true,
            )

        val snapshot = state.toCore()
        assertEquals(AutoTunnelNetworkType.CELLULAR, snapshot.network.type)
        assertEquals("", snapshot.network.ssid)
        assertEquals(listOf("Home"), snapshot.policy.trustedNetworkSsids)
        assertEquals(30.seconds, snapshot.policy.wifiStopDelay)
    }

    @Test
    fun `selection never prints its address or name`() {
        val selection = BluetoothCarSelection("synthetic-address", "Some Car")
        assertFalse(selection.toString().contains("synthetic"))
        assertFalse(selection.toString().contains("Some Car"))
    }

    @Test
    fun `connected is acl or profile, neither overrides the other`() {
        assertFalse(CarConnectionState().connected)
        assertTrue(CarConnectionState(acl = true).connected)
        assertTrue(CarConnectionState(profile = true).connected)
        // A profile poll seeing nothing must not clear a live ACL connection
        assertTrue(CarConnectionState(acl = true).withProfile(false).connected)
        // A missed or dropped ACL must not clear a profile the poll still sees
        assertTrue(CarConnectionState(profile = true).withAcl(false).connected)
        // Only both ending disconnects
        assertFalse(CarConnectionState(acl = true, profile = true).withAcl(false).withProfile(false).connected)
        // Already connected at service start: no ACL event, first poll finds the profile
        assertTrue(CarConnectionState().withProfile(true).connected)
    }
}
