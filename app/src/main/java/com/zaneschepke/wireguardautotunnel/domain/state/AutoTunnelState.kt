package com.zaneschepke.wireguardautotunnel.domain.state

import com.zaneschepke.networkmonitor.LocalClientWifi
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelMode
import com.zaneschepke.wireguardautotunnel.domain.model.AutoTunnelSettings
import com.zaneschepke.wireguardautotunnel.domain.model.TunnelConfig

data class AutoTunnelState(
    val networkState: NetworkState = NetworkState(),
    val settings: AutoTunnelSettings = AutoTunnelSettings(),
    val tunnelMode: TunnelMode = TunnelMode.VPN,
    val tunnels: List<TunnelConfig> = emptyList(),
    // Debounced separately from networkState.activeNetwork's raw captive-portal capability.
    // Android's captive portal can flap on flaky networks, so this only reports
    // false once the raw signal has held false for a certain duration.
    val confirmedCaptivePortal: Boolean = false,
    // Debounced separately from networkState.hasUsableNetwork. Android's connectivity
    // validation can flap true/false for an extended period during network transitions
    val confirmedHasUsableNetwork: Boolean = false,
    // A local-only client Wi-Fi the user explicitly trusted, like a wireless Android Auto head
    // unit. It sits beside networkState rather than in it: the underlay is still whatever
    // networkState says, and only auto tunnel policy sees this.
    val trustedLocalWifi: LocalClientWifi? = null,
    // Android Auto is projecting, or the user's selected car is connected over Bluetooth, or a
    // grace after one of those ended has not run out. Projection needs no selection or permission;
    // Bluetooth is what covers a tunnel already up before the car can project.
    val carSuppression: Boolean = false,
    // Another app's VPN is connected, never our own
    val otherVpnActive: Boolean = false,
)
