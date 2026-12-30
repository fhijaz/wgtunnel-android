package com.zaneschepke.networkmonitor.util

/** Sticky system broadcast */
internal const val TETHER_STATE_CHANGED_ACTION = "android.net.conn.TETHER_STATE_CHANGED"

/** Extra on [TETHER_STATE_CHANGED_ACTION]: currently tethered iface names. */
internal const val EXTRA_ACTIVE_TETHER_IFACES = "tetherArray"

/** Extra on [TETHER_STATE_CHANGED_ACTION]: local-only (no forwarding) iface names. */
internal const val EXTRA_ACTIVE_LOCAL_ONLY_IFACES = "android.net.extra.ACTIVE_LOCAL_ONLY"

/**
 * Interface names used by the phone when it is the AP or P2P group owner, not a STA client. `wlan1`
 * is intentionally omitted: some devices use it as a second STA radio.
 */
internal fun interfaceNameLooksLikeSoftApOrP2p(name: String?): Boolean {
    val n = name?.lowercase() ?: return false
    return n.startsWith("ap_") ||
        n.startsWith("softap") ||
        n.startsWith("p2p") ||
        n.startsWith("swlan") ||
        n.startsWith("wlan-ap") ||
        n == "ap0"
}

/**
 * A network the phone serves rather than joins: a P2P group, a soft access point interface, or an
 * interface the tethering broadcast lists as tethered or local-only.
 */
private fun looksLikeServedWifi(
    interfaceName: String?,
    hasWifiP2p: Boolean,
    tetheredIfaces: Set<String>,
): Boolean {
    if (hasWifiP2p) return true
    if (interfaceNameLooksLikeSoftApOrP2p(interfaceName)) return true
    return !interfaceName.isNullOrEmpty() && interfaceName in tetheredIfaces
}

/**
 * Wireless Android Auto is often a real associated STA (wlan0, real networkId/SSID) with no
 * INTERNET capability and no HEAD_UNIT/P2P flag. Those networks must still be ignored as the
 * underlay, which is what this decides. [isLocalClientWifi] is the narrower question auto tunnel
 * asks about the same networks.
 */
internal fun looksLikeServedOrLocalWifi(
    interfaceName: String?,
    hasLocalNetwork: Boolean,
    hasHeadUnit: Boolean,
    hasWifiP2p: Boolean,
    hasInternet: Boolean,
    tetheredIfaces: Set<String>,
): Boolean {
    if (looksLikeServedWifi(interfaceName, hasWifiP2p, tetheredIfaces)) return true
    // Local-only STA (Wireless Android Auto, SoftAP named wlan0/wlan1, etc.)
    return hasLocalNetwork || hasHeadUnit || !hasInternet
}

/**
 * A Wi-Fi the phone joined, as opposed to one it serves, offered to auto tunnel as a candidate.
 *
 * Deliberately broad, because the caller only ever acts on a network the user explicitly trusted
 * by SSID or BSSID. Head units show up in too many shapes to filter here: local-only with no
 * INTERNET, a plain access point that advertises INTERNET but never validates, or Wi-Fi Direct
 * (P2P). Filtering any of those out made the trusted rule unreachable. Only a soft access point
 * interface or an interface the tethering broadcast lists is excluded, so the phone's own hotspot
 * cannot pass by borrowing a trusted name.
 */
internal fun isLocalClientWifi(
    interfaceName: String?,
    hasLocalNetwork: Boolean,
    hasHeadUnit: Boolean,
    hasWifiP2p: Boolean,
    hasInternet: Boolean,
    tetheredIfaces: Set<String>,
): Boolean {
    val n = interfaceName?.lowercase()
    val softAp =
        n != null &&
            (n.startsWith("ap_") ||
                n.startsWith("softap") ||
                n.startsWith("swlan") ||
                n.startsWith("wlan-ap") ||
                n == "ap0")
    if (softAp) return false
    return interfaceName.isNullOrEmpty() || interfaceName !in tetheredIfaces
}

/**
 * Ethernet the phone serves or that only reaches a local link, like the Linux terminal VM's
 * `avf_tap_fixed` (LOCAL_NETWORK). It must never stand in for the real underlay. Missing INTERNET
 * alone is not checked, since LAN-only wired setups are valid underlays.
 */
internal fun looksLikeServedOrLocalEthernet(
    interfaceName: String?,
    hasLocalNetwork: Boolean,
    tetheredIfaces: Set<String>,
): Boolean {
    if (hasLocalNetwork) return true
    return !interfaceName.isNullOrEmpty() && interfaceName in tetheredIfaces
}
