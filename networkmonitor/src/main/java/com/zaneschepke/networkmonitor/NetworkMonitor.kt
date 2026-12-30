package com.zaneschepke.networkmonitor

import kotlinx.coroutines.flow.StateFlow

interface NetworkMonitor {
    val connectivityStateFlow: StateFlow<ConnectivityState?>

    /**
     * Local-only client Wi-Fi networks, kept apart from [connectivityStateFlow] so they can never
     * be mistaken for the underlay. Served hotspot, access point and P2P networks are excluded.
     */
    val localClientWifiFlow: StateFlow<List<LocalClientWifi>>

    fun checkPermissionsAndUpdateState()
}
