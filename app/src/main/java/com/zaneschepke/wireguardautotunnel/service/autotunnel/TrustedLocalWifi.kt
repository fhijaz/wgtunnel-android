package com.zaneschepke.wireguardautotunnel.service.autotunnel

import com.wgtunnel.backend.autotunnel.WildcardMatcher.matchesWildcardList
import com.zaneschepke.networkmonitor.AndroidNetworkMonitor
import com.zaneschepke.networkmonitor.LocalClientWifi
import com.zaneschepke.wireguardautotunnel.domain.model.AutoTunnelSettings

/**
 * The local-only client Wi-Fi auto tunnel should act on, if any. Only a network the user explicitly
 * trusted counts, so an unknown head unit, a neighbour's local network or anything else without
 * internet stays ignored exactly as before.
 *
 * Matching mirrors the core engine: exact first, then the core wildcard matcher itself when
 * wildcards are on, so the two cannot drift apart. A redacted identity never matches, not even a
 * catch-all wildcard, since that would trust every local network Android refuses to name.
 */
fun List<LocalClientWifi>.firstTrusted(settings: AutoTunnelSettings): LocalClientWifi? =
    firstOrNull {
        it.isTrusted(settings)
    }

fun LocalClientWifi.isTrusted(settings: AutoTunnelSettings): Boolean =
    matchesTrusted(
        value = ssid,
        unknown = AndroidNetworkMonitor.ANDROID_UNKNOWN_SSID,
        trustedList = settings.trustedNetworkSSIDs,
        wildcardsEnabled = settings.isWildcardsEnabled,
    ) ||
        matchesTrusted(
            value = bssid,
            unknown = AndroidNetworkMonitor.ANDROID_UNKNOWN_BSSID,
            trustedList = settings.trustedNetworkBSSIDs,
            wildcardsEnabled = settings.isWildcardsEnabled,
        )

private fun matchesTrusted(
    value: String,
    unknown: String,
    trustedList: List<String>,
    wildcardsEnabled: Boolean,
): Boolean {
    if (value.isBlank() || value == unknown) return false
    if (trustedList.contains(value)) return true
    if (!wildcardsEnabled) return false
    // A rule the wildcard matcher cannot compile trusts nothing here
    return runCatching { trustedList.matchesWildcardList(value) }.getOrDefault(false)
}
