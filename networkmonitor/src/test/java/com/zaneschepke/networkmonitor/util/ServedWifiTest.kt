package com.zaneschepke.networkmonitor.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServedWifiTest {

    private fun localClient(
        interfaceName: String? = "wlan0",
        hasLocalNetwork: Boolean = false,
        hasHeadUnit: Boolean = false,
        hasWifiP2p: Boolean = false,
        hasInternet: Boolean = false,
        tetheredIfaces: Set<String> = emptySet(),
    ) =
        isLocalClientWifi(
            interfaceName = interfaceName,
            hasLocalNetwork = hasLocalNetwork,
            hasHeadUnit = hasHeadUnit,
            hasWifiP2p = hasWifiP2p,
            hasInternet = hasInternet,
            tetheredIfaces = tetheredIfaces,
        )

    @Test
    fun `head unit without internet is a local client network`() {
        assertTrue(localClient())
        assertTrue(localClient(hasHeadUnit = true))
        assertTrue(localClient(hasLocalNetwork = true))
        // A head unit that also offers internet is still local for auto tunnel purposes
        assertTrue(localClient(hasHeadUnit = true, hasInternet = true))
    }

    @Test
    fun `any joined wifi is a candidate, trust is decided by the caller`() {
        // A head unit access point can advertise INTERNET and never validate, and wireless
        // Android Auto can also arrive over Wi-Fi Direct
        assertTrue(localClient(hasInternet = true))
        assertTrue(localClient(hasWifiP2p = true))
        assertTrue(localClient(interfaceName = "p2p-wlan0-0", hasWifiP2p = true))
    }

    @Test
    fun `served networks are never local client networks`() {
        assertFalse(localClient(interfaceName = "ap_wlan0"))
        assertFalse(localClient(interfaceName = "softap0"))
        assertFalse(localClient(interfaceName = "swlan0"))
        assertFalse(localClient(interfaceName = "wlan-ap0"))
        assertFalse(localClient(interfaceName = "ap0"))
        // A hotspot on a plain station interface, as the tethering broadcast reports it
        assertFalse(localClient(interfaceName = "wlan1", tetheredIfaces = setOf("wlan1")))
        assertFalse(
            localClient(
                hasHeadUnit = true,
                interfaceName = "wlan1",
                tetheredIfaces = setOf("wlan1"),
            ),
        )
    }

    @Test
    fun `underlay selection is unchanged`() {
        fun servedOrLocal(
            interfaceName: String? = "wlan0",
            hasLocalNetwork: Boolean = false,
            hasHeadUnit: Boolean = false,
            hasWifiP2p: Boolean = false,
            hasInternet: Boolean = true,
            tetheredIfaces: Set<String> = emptySet(),
        ) =
            looksLikeServedOrLocalWifi(
                interfaceName = interfaceName,
                hasLocalNetwork = hasLocalNetwork,
                hasHeadUnit = hasHeadUnit,
                hasWifiP2p = hasWifiP2p,
                hasInternet = hasInternet,
                tetheredIfaces = tetheredIfaces,
            )

        assertFalse(servedOrLocal())
        assertTrue(servedOrLocal(hasInternet = false))
        assertTrue(servedOrLocal(hasHeadUnit = true))
        assertTrue(servedOrLocal(hasLocalNetwork = true))
        assertTrue(servedOrLocal(hasWifiP2p = true))
        assertTrue(servedOrLocal(interfaceName = "ap_wlan0"))
        assertTrue(servedOrLocal(interfaceName = "wlan1", tetheredIfaces = setOf("wlan1")))
    }
}
