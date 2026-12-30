package com.zaneschepke.wireguardautotunnel.service.autotunnel

import android.net.NetworkCapabilities
import com.wgtunnel.backend.autotunnel.AutoTunnelNetwork
import com.wgtunnel.backend.autotunnel.AutoTunnelNetworkType
import com.wgtunnel.backend.autotunnel.AutoTunnelPolicy
import com.wgtunnel.backend.autotunnel.AutoTunnelSnapshot
import com.wgtunnel.backend.autotunnel.AutoTunnelTunnel
import com.zaneschepke.networkmonitor.ActiveNetwork
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelMode
import com.zaneschepke.wireguardautotunnel.domain.model.TunnelConfig
import com.zaneschepke.wireguardautotunnel.domain.state.AutoTunnelState
import kotlin.time.Duration.Companion.seconds

/**
 * Policy-only name for "Android Auto, or the selected car, is here". The core engine already stops
 * every tunnel it manages on a trusted Wi-Fi and leaves manual override semantics alone, so car
 * suppression reuses that exact path instead of a second stop mechanism. No real network is named
 * this, and it is only ever trusted in the snapshot built while suppression holds.
 */
const val CAR_POLICY_SSID = "wgtunnel-android-auto-car"

fun AutoTunnelState.toCore(): AutoTunnelSnapshot {
    val wifi = networkState.activeNetwork as? ActiveNetwork.Wifi
    val localWifi = trustedLocalWifi
    val car = carSuppression
    return AutoTunnelSnapshot(
        network =
            AutoTunnelNetwork(
                // A trusted local-only Wi-Fi wins over the underlay for policy only. The tunnel
                // backend still sees the real underlay, so nothing tries to route over a head
                // unit, but the trusted rule the user wrote can finally stop the tunnel.
                type =
                    if (car || localWifi != null) {
                        AutoTunnelNetworkType.WIFI
                    } else {
                        when (networkState.activeNetwork) {
                            is ActiveNetwork.Wifi -> AutoTunnelNetworkType.WIFI
                            is ActiveNetwork.Ethernet -> AutoTunnelNetworkType.ETHERNET
                            is ActiveNetwork.Cellular -> AutoTunnelNetworkType.CELLULAR
                            is ActiveNetwork.Disconnected -> AutoTunnelNetworkType.DISCONNECTED
                        }
                    },
                ssid = if (car) CAR_POLICY_SSID else localWifi?.ssid ?: wifi?.ssid.orEmpty(),
                bssid = if (car) "" else localWifi?.bssid ?: wifi?.bssid.orEmpty(),
                // The core engine does nothing at all without a usable network unless stop on
                // no internet is on, and a head unit has no internet by design. This network is
                // already explicitly trusted, so the only decision it can produce is a stop,
                // which needs no underlay. The Wi-Fi stop delay still applies.
                hasUsableNetwork = car || localWifi != null || confirmedHasUsableNetwork,
                // Debounced. Reacts to detected immediately but only cleared once false has
                // held stable for a duration
                captivePortal =
                    !car && (localWifi?.captivePortal ?: (wifi != null && confirmedCaptivePortal)),
                // Internet confirmed again on the same network clears unreachable tunnels
                isValidated =
                    networkState.activeNetwork.capabilities?.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_VALIDATED,
                    ) == true,
            ),
        policy =
            AutoTunnelPolicy(
                isTunnelOnWifiEnabled = settings.isTunnelOnWifiEnabled,
                isTunnelOnEthernetEnabled = settings.isTunnelOnEthernetEnabled,
                isTunnelOnMobileDataEnabled = settings.isTunnelOnMobileDataEnabled,
                isWildcardsEnabled = settings.isWildcardsEnabled,
                isStopOnNoInternetEnabled = settings.isStopOnNoInternetEnabled,
                disableTunnelOnCaptivePortal = settings.disableTunnelOnCaptivePortal,
                trustedNetworkSsids =
                    // Only the sentinel, so a wildcard exclusion cannot block the car
                    if (car) listOf(CAR_POLICY_SSID) else settings.trustedNetworkSSIDs,
                trustedNetworkBssids = settings.trustedNetworkBSSIDs,
                // The car is already connecting; a stop delay would lose the Wi-Fi handoff
                wifiStopDelay = if (car) 0.seconds else settings.wifiStopDelaySec.seconds,
                respectOtherVpn = settings.isRespectOtherVpnEnabled,
                isFallbackEnabled = settings.isTunnelFallbackEnabled,
            ),
        tunnels = tunnels.map { it.toCore(tunnels) },
        // Proxy mode doesn't use Android's VPN, so it runs alongside another VPN
        otherVpnActive = otherVpnActive && tunnelMode == TunnelMode.VPN,
    )
}

private fun TunnelConfig.toCore(tunnels: List<TunnelConfig>): AutoTunnelTunnel {
    return AutoTunnelTunnel(
        id = id.toLong(),
        name = name,
        isPrimaryTunnel = isPrimaryTunnel,
        isEthernetTunnel = isEthernetTunnel,
        isMobileDataTunnel = isMobileDataTunnel,
        tunnelNetworks = tunnelNetworks,
        tunnelBssids = tunnelBSSIDs,
        onUnreachable = onUnreachable,
        failoverTiming = failoverTiming,
        fallbackTunnelIds = resolveFallbacks(tunnels).map { it.id.toLong() },
    )
}
