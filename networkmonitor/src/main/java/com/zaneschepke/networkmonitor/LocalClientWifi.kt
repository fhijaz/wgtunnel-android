package com.zaneschepke.networkmonitor

/**
 * A Wi-Fi the phone is associated to as a client that only reaches a local link, like a wireless
 * Android Auto head unit. It is deliberately not an [ActiveNetwork]: it must never become the
 * tunnel underlay or feed DNS and IPv6 readings. Auto tunnel is the only consumer, and only for
 * networks the user explicitly trusted.
 */
data class LocalClientWifi(
    val ssid: String,
    val bssid: String,
    val networkId: String,
    val captivePortal: Boolean = false,
) {
    // Users share logs, so the identity stays out of them
    override fun toString(): String =
        "LocalClientWifi(networkId=$networkId, captivePortal=$captivePortal)"
}
