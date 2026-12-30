package com.zaneschepke.wireguardautotunnel.service.autotunnel

import com.zaneschepke.wireguardautotunnel.util.extensions.debounceFalling
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Whether the selected car alone suppresses tunnels. Only the one device the user picked counts,
 * and with no selection Bluetooth never suppresses anything.
 */
fun bluetoothSuppressionActive(selected: Boolean, bluetoothConnected: Boolean) =
    selected && bluetoothConnected

/** Latched suppression sources, kept apart so the log can say which one is holding. */
data class TunnelSuppression(val bluetooth: Boolean = false, val projection: Boolean = false) {
    val active: Boolean
        get() = bluetooth || projection
}

/**
 * Tunnel suppression for Android Auto, from two independent signals.
 *
 * Projection alone is enough, with no car selected and no Bluetooth permission: a field log showed
 * projection beginning, auto tunnel starting the tunnel about eight seconds later on an already
 * settled cellular network, and projection dying about 0.4 seconds after the VPN interface was
 * created. The upstream Android Auto delay could not prevent that, since it only debounces network
 * identity changes and projection never reached the policy snapshot at all. Here projecting turns
 * suppression on immediately, so the snapshot the reconciler sees is a trusted network with no stop
 * delay, which both blocks a start and stops a tunnel auto tunnel manages.
 *
 * Bluetooth covers the opposite case, a tunnel already up before the car can project at all, which
 * projection can never see. The graces are separate on purpose: the Bluetooth path keeps its short
 * grace, while projection gets a longer one so a head unit that flapped can retry without the tunnel
 * restarting in between. Each source is latched before they are combined, so neither ending can
 * release the other.
 */
fun tunnelSuppressionFlow(
    bluetooth: Flow<Boolean>,
    projecting: Flow<Boolean>,
    bluetoothGrace: Duration,
    projectionGrace: Duration,
): Flow<TunnelSuppression> =
    combine(
            bluetooth.debounceFalling(bluetoothGrace).distinctUntilChanged(),
            projecting.debounceFalling(projectionGrace).distinctUntilChanged(),
        ) { bluetoothLatched, projectionLatched ->
            TunnelSuppression(bluetooth = bluetoothLatched, projection = projectionLatched)
        }
        .distinctUntilChanged()
