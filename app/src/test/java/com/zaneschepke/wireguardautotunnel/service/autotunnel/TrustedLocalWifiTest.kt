package com.zaneschepke.wireguardautotunnel.service.autotunnel

import com.wgtunnel.backend.autotunnel.AutoTunnelNetworkType
import com.zaneschepke.networkmonitor.ActiveNetwork
import com.zaneschepke.networkmonitor.AndroidNetworkMonitor
import com.zaneschepke.networkmonitor.LocalClientWifi
import com.zaneschepke.wireguardautotunnel.domain.model.AutoTunnelSettings
import com.zaneschepke.wireguardautotunnel.domain.state.AutoTunnelState
import com.zaneschepke.wireguardautotunnel.domain.state.NetworkState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrustedLocalWifiTest {

    private val car =
        LocalClientWifi(ssid = "Car-123", bssid = "AA:BB:CC:DD:EE:FF", networkId = "42")

    @Test
    fun `exact ssid and bssid rules trust a local network`() {
        assertTrue(car.isTrusted(AutoTunnelSettings(trustedNetworkSSIDs = listOf("Car-123"))))
        assertTrue(
            car.isTrusted(AutoTunnelSettings(trustedNetworkBSSIDs = listOf("AA:BB:CC:DD:EE:FF"))),
        )
        assertFalse(car.isTrusted(AutoTunnelSettings(trustedNetworkSSIDs = listOf("Home"))))
        assertFalse(car.isTrusted(AutoTunnelSettings()))
        // Names are case sensitive, as in the core engine
        assertFalse(car.isTrusted(AutoTunnelSettings(trustedNetworkSSIDs = listOf("car-123"))))
    }

    @Test
    fun `wildcards only apply when enabled and honour exclusions`() {
        val rules = listOf("Car-*")
        assertFalse(car.isTrusted(AutoTunnelSettings(trustedNetworkSSIDs = rules)))
        assertTrue(
            car.isTrusted(
                AutoTunnelSettings(trustedNetworkSSIDs = rules, isWildcardsEnabled = true),
            ),
        )
        assertFalse(
            car.isTrusted(
                AutoTunnelSettings(
                    trustedNetworkSSIDs = listOf("Car-*", "!Car-1*"),
                    isWildcardsEnabled = true,
                ),
            ),
        )
        assertTrue(
            car.isTrusted(
                AutoTunnelSettings(
                    trustedNetworkBSSIDs = listOf("AA:BB:*"),
                    isWildcardsEnabled = true,
                ),
            ),
        )
        // A rule that does not compile trusts nothing instead of throwing
        assertFalse(
            car.isTrusted(
                AutoTunnelSettings(trustedNetworkSSIDs = listOf("["), isWildcardsEnabled = true),
            ),
        )
    }

    @Test
    fun `a redacted identity is never trusted`() {
        val redacted =
            LocalClientWifi(
                ssid = AndroidNetworkMonitor.ANDROID_UNKNOWN_SSID,
                bssid = AndroidNetworkMonitor.ANDROID_UNKNOWN_BSSID,
                networkId = "43",
            )
        assertFalse(
            redacted.isTrusted(
                AutoTunnelSettings(
                    trustedNetworkSSIDs = listOf("*"),
                    trustedNetworkBSSIDs = listOf("*"),
                    isWildcardsEnabled = true,
                ),
            ),
        )
        // One readable half is enough
        assertTrue(
            redacted
                .copy(bssid = "AA:BB:CC:DD:EE:FF")
                .isTrusted(AutoTunnelSettings(trustedNetworkBSSIDs = listOf("AA:BB:CC:DD:EE:FF"))),
        )
    }

    @Test
    fun `only trusted candidates are surfaced`() {
        val other = LocalClientWifi(ssid = "Printer", bssid = "11:22:33:44:55:66", networkId = "44")
        val settings = AutoTunnelSettings(trustedNetworkSSIDs = listOf("Car-123"))
        assertEquals(car, listOf(other, car).firstTrusted(settings))
        assertNull(listOf(other).firstTrusted(settings))
        assertNull(emptyList<LocalClientWifi>().firstTrusted(settings))
    }

    @Test
    fun `trusted local wifi reaches the core as wifi even without a usable underlay`() {
        val state =
            AutoTunnelState(
                networkState =
                    NetworkState(activeNetwork = ActiveNetwork.Cellular(network = null)),
                settings = AutoTunnelSettings(trustedNetworkSSIDs = listOf("Car-123")),
                confirmedHasUsableNetwork = false,
                trustedLocalWifi = car,
            )

        val network = state.toCore().network
        assertEquals(AutoTunnelNetworkType.WIFI, network.type)
        assertEquals("Car-123", network.ssid)
        assertEquals("AA:BB:CC:DD:EE:FF", network.bssid)
        // The core engine does nothing without this, and a head unit has no internet
        assertTrue(network.hasUsableNetwork)
        assertFalse(network.captivePortal)
    }

    @Test
    fun `without a trusted local wifi the underlay is reported as before`() {
        val state =
            AutoTunnelState(
                networkState =
                    NetworkState(activeNetwork = ActiveNetwork.Cellular(network = null)),
                confirmedHasUsableNetwork = false,
            )

        val network = state.toCore().network
        assertEquals(AutoTunnelNetworkType.CELLULAR, network.type)
        assertEquals("", network.ssid)
        assertFalse(network.hasUsableNetwork)
    }
}
