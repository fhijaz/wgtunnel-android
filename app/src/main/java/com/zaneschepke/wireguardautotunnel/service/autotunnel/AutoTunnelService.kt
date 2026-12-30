package com.zaneschepke.wireguardautotunnel.service.autotunnel

import android.content.Intent
import android.net.Network
import androidx.core.app.ServiceCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import co.touchlab.kermit.Logger
import com.wgtunnel.backend.Backend
import com.wgtunnel.backend.autotunnel.AutoTunnelReconciler
import com.wgtunnel.backend.model.BackendMode
import com.wgtunnel.backend.state.BackendStatus
import com.zaneschepke.networkmonitor.ActiveNetwork
import com.zaneschepke.networkmonitor.AndroidNetworkMonitor
import com.zaneschepke.networkmonitor.NetworkMonitor
import com.zaneschepke.networkmonitor.StableNetworkEngine
import com.zaneschepke.networkmonitor.VpnState
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.core.detection.WifiDetectionAccess
import com.zaneschepke.wireguardautotunnel.core.orchestration.TunnelCoordinator
import com.zaneschepke.wireguardautotunnel.di.Dispatcher
import com.zaneschepke.wireguardautotunnel.domain.enums.NotificationAction
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelMode
import com.zaneschepke.wireguardautotunnel.domain.model.AutoTunnelSettings
import com.zaneschepke.wireguardautotunnel.domain.model.TunnelConfig
import com.zaneschepke.wireguardautotunnel.domain.model.hasWifiRules
import com.zaneschepke.wireguardautotunnel.domain.repository.AutoTunnelSettingsRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.GeneralSettingRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.TunnelRepository
import com.zaneschepke.wireguardautotunnel.domain.state.AutoTunnelState
import com.zaneschepke.wireguardautotunnel.domain.state.WifiDetectionIssue
import com.zaneschepke.wireguardautotunnel.domain.state.toDomain
import com.zaneschepke.wireguardautotunnel.notification.AndroidNotificationService
import com.zaneschepke.wireguardautotunnel.notification.NotificationService
import com.zaneschepke.wireguardautotunnel.service.tile.AutoTunnelTileRefresher
import com.zaneschepke.wireguardautotunnel.util.Constants
import com.zaneschepke.wireguardautotunnel.util.extensions.debounceFalling
import com.zaneschepke.wireguardautotunnel.util.extensions.holdLastPresent
import com.zaneschepke.wireguardautotunnel.util.extensions.labelRes
import com.zaneschepke.wireguardautotunnel.util.extensions.settle
import com.zaneschepke.wireguardautotunnel.util.extensions.to
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.scan
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import org.koin.android.ext.android.inject
import org.koin.core.qualifier.named

private val log = Logger.withTag("AutoTunnelService")

class AutoTunnelService : LifecycleService() {

    private val networkEngine: StableNetworkEngine by inject()

    private val networkMonitor: NetworkMonitor by inject()

    private val notificationService: NotificationService by inject()

    private val ioDispatcher: CoroutineDispatcher by inject(named(Dispatcher.IO))

    private val stateHolder: AutoTunnelStateHolder by inject()

    private val autoTunnelRepository: AutoTunnelSettingsRepository by inject()
    private val settingsRepository: GeneralSettingRepository by inject()
    private val tunnelsRepository: TunnelRepository by inject()
    private val tunnelCoordinator: TunnelCoordinator by inject()
    private val backend: Backend by inject()
    private val autoTunnelEvents: AutoTunnelEvents by inject()
    private val detectionAccess: WifiDetectionAccess by inject()

    // Kept out of the network flow, so a VPN change never restarts its settle. Shared, as the auto
    // tunnel state has more than one collector.
    private val otherVpnActive: Flow<Boolean> by lazy {
        combine(networkEngine.stableState.map { it?.state?.vpnState }, backend.status) {
                vpnState,
                status ->
                vpnState to status
            }
            .scan(VpnOwnership()) { ownership, pair -> ownership.next(pair.first, pair.second) }
            .drop(1)
            .map { it.otherActive }
            .distinctUntilChanged()
            .onEach { log.i { "Another VPN connected: $it" } }
            .shareIn(lifecycleScope, SharingStarted.WhileSubscribed(), replay = 1)
    }

    private val reconciler by lazy {
        AutoTunnelReconciler(
            scope = CoroutineScope(lifecycleScope.coroutineContext + ioDispatcher),
            status = backend.status,
            host = AndroidAutoTunnelHost(tunnelCoordinator, tunnelsRepository, autoTunnelEvents),
            startupSettle = STARTUP_SETTLE_MS.milliseconds,
        )
    }

    // Latest redacted values for the periodic diagnostic line only
    @Volatile private var projectingNow = false
    @Volatile private var suppressionNow = false

    private val androidAutoProjecting: Flow<Boolean> by lazy {
        AndroidAutoConnection.projecting(this)
            .onEach {
                projectingNow = it
                log.i { "Android Auto projecting: $it" }
            }
            .shareIn(lifecycleScope, SharingStarted.WhileSubscribed(), replay = 1)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val autoTunnelStateFlow: Flow<AutoTunnelState> by lazy {
        // Some head units drop and rejoin their Wi-Fi repeatedly, and each tunnel change can
        // restart Android Auto, so network changes must hold longer while it is connected
        val settleLonger =
            combine(
                    androidAutoProjecting,
                    autoTunnelRepository.flow.map { it.isAndroidAutoSettleEnabled },
                ) { projecting, enabled ->
                    projecting && enabled
                }
                .distinctUntilChanged()

        // Add stabilization to network identity
        val networkFlow =
            networkEngine.stableState
                .mapNotNull { it?.state?.toDomain() }
                .settle(
                    NETWORK_IDENTITY_SETTLE_MS.milliseconds,
                    ANDROID_AUTO_SETTLE_MS.milliseconds,
                    settleLonger,
                )

        val settingsFlow = combineSettings()

        // A local-only client Wi-Fi never becomes the active network, so a trusted head unit was
        // invisible and its rule could not stop the tunnel. Trust is decided here, against live
        // settings, so trusting the network while already associated to it works without the
        // network callback firing again. Loss is held so a flapping head unit does not restart
        // the tunnel between attempts, and the same settle as the underlay applies after that.
        var lastLocalWifiDiagnostic: String? = null
        val trustedLocalWifiFlow =
            combine(networkMonitor.localClientWifiFlow, autoTunnelRepository.flow) {
                    candidates,
                    settings ->
                    val trusted = candidates.firstTrusted(settings)
                    // Counts and yes/no only, never a network name
                    val diagnostic =
                        "AADIAG auto tunnel candidates=${candidates.size} " +
                            "identitiesKnown=" +
                            candidates.count {
                                it.ssid != AndroidNetworkMonitor.ANDROID_UNKNOWN_SSID ||
                                    it.bssid != AndroidNetworkMonitor.ANDROID_UNKNOWN_BSSID
                            } +
                            " trustedMatch=${trusted != null} " +
                            "trustedSsids=${settings.trustedNetworkSSIDs.size} " +
                            "trustedBssids=${settings.trustedNetworkBSSIDs.size} " +
                            "wildcards=${settings.isWildcardsEnabled} " +
                            "stopDelaySec=${settings.wifiStopDelaySec} " +
                            "tunnelOnWifi=${settings.isTunnelOnWifiEnabled} " +
                            "tunnelOnMobile=${settings.isTunnelOnMobileDataEnabled} " +
                            "autoTunnel=${settings.isAutoTunnelEnabled}"
                    if (diagnostic != lastLocalWifiDiagnostic) {
                        lastLocalWifiDiagnostic = diagnostic
                        log.i { diagnostic }
                    }
                    trusted
                }
                .distinctUntilChanged()
                .holdLastPresent(LOCAL_WIFI_LOSS_GRACE_MS.milliseconds)
                .distinctUntilChanged()
                // No settle here, on purpose. The 30 second Android Auto settle debounces the
                // value, so a head unit that drops its Wi-Fi during the attempt, which is the
                // exact failure this exists for, never reached auto tunnel at all. The loss
                // grace above already stops flapping from restarting the tunnel.
                .onEach { log.i { "AADIAG trusted local wifi present=${it != null}" } }

        // Detected captive portal state is trusted immediately, but cleared state
        // is only trusted once it's held for CAPTIVE_PORTAL_CLEAR_CONFIRM_MS without a change
        // to prevent flapping on flaky networks.
        val confirmedCaptivePortalFlow =
            networkFlow
                .map {
                    (it.activeNetwork as? ActiveNetwork.Wifi)?.requiresCaptivePortalLogin == true
                }
                .distinctUntilChanged()
                .debounceFalling(CAPTIVE_PORTAL_CLEAR_CONFIRM_MS.milliseconds)

        // Having a usable network is believed immediately, but losing it is only believed once
        // it's held false for NO_INTERNET_CONFIRM_MS without recovering as Android's connectivity
        // validation can flap for an extended period during network transitions
        val confirmedHasUsableNetworkFlow =
            networkFlow
                .map { it.hasUsableNetwork }
                .distinctUntilChanged()
                .debounceFalling(NO_INTERNET_CONFIRM_MS.milliseconds)

        // Two signals, because each covers a case the other cannot see. Projection alone
        // suppresses tunnels, with no car selected and no Bluetooth permission: a field log
        // showed projection beginning, the tunnel starting about eight seconds later on an
        // already settled cellular network, and projection dying about 0.4 seconds after the
        // VPN interface was created. The Android Auto settle above could not prevent that. It
        // only debounces network identity changes, and only while its switch is on, so a settled
        // network still desired a tunnel and projection never reached the policy snapshot. This
        // path does not depend on that switch. Bluetooth covers a tunnel already up before the
        // car can project at all, and only the selected device counts there.
        val bluetoothCarFlow =
            BluetoothCar.selectionFlow(this)
                .flatMapLatest { selection ->
                    combine(
                        BluetoothCar.connectedFlow(this, selection),
                        androidAutoProjecting,
                    ) { bluetoothConnected, projecting ->
                        log.i {
                            "AADIAG car selected=${selection != null} " +
                                "bluetooth=$bluetoothConnected projecting=$projecting"
                        }
                        bluetoothSuppressionActive(selection != null, bluetoothConnected)
                    }
                }
                .distinctUntilChanged()

        val carSuppressionFlow =
            tunnelSuppressionFlow(
                    bluetooth = bluetoothCarFlow,
                    projecting = androidAutoProjecting,
                    bluetoothGrace = BLUETOOTH_CAR_GRACE_MS.milliseconds,
                    projectionGrace = ANDROID_AUTO_PROJECTION_GRACE_MS.milliseconds,
                )
                .onEach {
                    suppressionNow = it.active
                    log.i {
                        "AADIAG car suppression=${it.active} bluetooth=${it.bluetooth} " +
                            "projection=${it.projection}"
                    }
                }
                // One receiver and one profile poll, however many collectors the state
                // flow has (the reconciler and the permission job both subscribe)
                .shareIn(lifecycleScope, SharingStarted.WhileSubscribed(), replay = 1)

        val baseFlow =
            combine(
                networkFlow,
                settingsFlow,
                confirmedCaptivePortalFlow,
                confirmedHasUsableNetworkFlow,
                trustedLocalWifiFlow,
            ) {
                network,
                (val first, val second, val third),
                confirmedCaptivePortal,
                confirmedHasUsableNetwork,
                trustedLocalWifi ->
                AutoTunnelState(
                    networkState = network,
                    settings = second,
                    tunnelMode = first,
                    tunnels = third,
                    confirmedCaptivePortal = confirmedCaptivePortal,
                    confirmedHasUsableNetwork = confirmedHasUsableNetwork,
                    trustedLocalWifi = trustedLocalWifi,
                )
            }

        // Suppression is combined last and never settled, so projecting reaches the reconciler
        // at once even while the network identity above is still in its 30 second settle. The
        // other VPN signal joins it here for the same reason upstream kept it out of the network
        // flow: a VPN change must never restart a settle, and it reaches the reconciler at once.
        combine(baseFlow, carSuppressionFlow, otherVpnActive) { state, suppression, otherVpn ->
                state.copy(carSuppression = suppression.active, otherVpnActive = otherVpn)
            }
            .distinctUntilChanged()
    }

    override fun onCreate() {
        super.onCreate()
        log.i { "AADIAG auto tunnel service start build=${BluetoothCar.BUILD_MARKER}" }
        stateHolder.setActive(true)
        launchWatcherNotification()
        observeActiveState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        log.d { "onStartCommand executed with startId: $startId" }
        start()
        return START_STICKY
    }

    fun start() {
        stateHolder.setActive(true)
        AutoTunnelTileRefresher.refresh(this)
        launchWatcherNotification()
    }

    private fun observeActiveState() =
        lifecycleScope.launch(ioDispatcher) {
            stateHolder.active.collectLatest { isActive ->
                if (!isActive) return@collectLatest
                supervisorScope {
                    launch { runReconciler() }
                    launch { runLocationPermissionsNotificationJob() }
                    launch { runDiagnosticLogJob() }
                }
            }
        }

    fun stop() {
        stateHolder.setActive(false)
        stopSelf()
    }

    override fun onDestroy() {
        reconciler.stop()
        tunnelCoordinator.userOverrideListener = null
        stateHolder.vpnRevokedListener = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stateHolder.setActive(false)
        AutoTunnelTileRefresher.refresh(this)
        super.onDestroy()
    }

    /**
     * One redacted state line every 30 seconds while the service runs. The exported log only
     * backfills the last few hundred lines, so one-time startup diagnostics are routinely lost;
     * this makes any exported window show the setup and car state. Yes/no only, no identifiers, and
     * each tick is guarded so it can never take the service down.
     */
    private suspend fun runDiagnosticLogJob() {
        while (true) { // delay below is the cancellation point
            runCatching {
                val selected = BluetoothCar.selection(this) != null
                val bluetoothOn =
                    BluetoothCar.adapter(this)?.let {
                        runCatching { it.isEnabled }.getOrDefault(false)
                    } ?: false
                log.i {
                    "AADIAG state build=${BluetoothCar.BUILD_MARKER} carSelected=$selected " +
                        "btPermission=${BluetoothCar.hasPermission(this)} " +
                        "bluetoothOn=$bluetoothOn " +
                        "btConnected=${selected && BluetoothCar.diagnostic.btConnected} " +
                        "projecting=$projectingNow suppression=$suppressionNow"
                }
            }
            delay(DIAGNOSTIC_LOG_MS)
        }
    }

    private suspend fun runReconciler() {
        // The wait is unbounded and the reconciler's actions are not cancellable, so it goes first
        tunnelCoordinator.awaitReady()
        tunnelCoordinator.userOverrideListener = { reconciler.notifyUserOverride() }
        stateHolder.vpnRevokedListener = { reconciler.notifyVpnRevoked() }
        reconciler.start(autoTunnelStateFlow.map { it.toCore() })
        try {
            awaitCancellation()
        } finally {
            reconciler.stop()
            tunnelCoordinator.userOverrideListener = null
            stateHolder.vpnRevokedListener = null
        }
    }

    private fun launchWatcherNotification(
        description: String = getString(R.string.monitoring_state_changes),
    ) {
        val notification =
            notificationService.createNotification(
                AndroidNotificationService.NotificationChannels.AutoTunnel,
                title = getString(R.string.auto_tunnel_title),
                description = description,
                actions =
                    listOf(
                        notificationService.createNotificationAction(
                            NotificationAction.AUTO_TUNNEL_OFF,
                        ),
                    ),
                onGoing = true,
                groupKey = NotificationService.AUTO_TUNNEL_GROUP_KEY,
                isGroupSummary = true,
            )
        ServiceCompat.startForeground(
            this,
            NotificationService.AUTO_TUNNEL_NOTIFICATION_ID,
            notification,
            Constants.SPECIAL_USE_SERVICE_TYPE_ID,
        )
    }

    private fun combineSettings():
        Flow<Triple<TunnelMode, AutoTunnelSettings, List<TunnelConfig>>> {
        return combine(
                settingsRepository.flow.map { it.tunnelMode }.distinctUntilChanged(),
                autoTunnelRepository.flow,
                tunnelsRepository.userTunnelsFlow,
            ) { appMode, autoTunnel, tunnels ->
                Triple(appMode, autoTunnel, tunnels)
            }
            .distinctUntilChanged()
    }

    /** Warns when Wi-Fi rules are set but the detection method can't read Wi-Fi details */
    private suspend fun runLocationPermissionsNotificationJob() {
        combine(
                autoTunnelStateFlow,
                detectionAccess.shizuku,
                detectionAccess.rootGranted,
            ) { (val networkState, val settings, val tunnels), shizuku, rootGranted ->
                WifiDetectionIssue.of(
                        method = settings.wifiDetectionMethod,
                        locationPermissionGranted = networkState.locationPermissionGranted,
                        locationServicesEnabled = networkState.locationServicesEnabled,
                        shizuku = shizuku,
                        rootGranted = rootGranted,
                    )
                    .takeIf { settings.hasWifiRules(tunnels) }
            }
            .distinctUntilChanged()
            .collect { issue ->
                // Older versions showed location services under its own id
                notificationService.remove(NotificationService.AUTO_TUNNEL_LOCATION_SERVICES_ID)
                if (issue == null) {
                    notificationService.remove(
                        NotificationService.AUTO_TUNNEL_LOCATION_PERMISSION_ID,
                    )
                    return@collect
                }
                notificationService.show(
                    NotificationService.AUTO_TUNNEL_LOCATION_PERMISSION_ID,
                    notificationService.createNotification(
                        AndroidNotificationService.NotificationChannels.AutoTunnel,
                        title = getString(R.string.wifi_detection_not_set_up),
                        description = getString(issue.labelRes),
                    ),
                )
            }
    }

    /**
     * Below Android 11 a VPN's owner isn't shown. VPN networks that were up while we ran a VPN
     * tunnel or the kill switch are taken as ours, so our own VPN going down after a revoke isn't
     * mistaken for another app's.
     */
    private data class VpnOwnership(
        val ours: Set<Network> = emptySet(),
        val otherActive: Boolean = false,
    ) {
        fun next(vpnState: VpnState?, status: BackendStatus): VpnOwnership {
            if (vpnState !is VpnState.Active) return VpnOwnership()
            vpnState.isOtherApp?.let {
                return VpnOwnership(otherActive = it)
            }
            val running =
                status.killSwitch.enabled ||
                    status.activeTunnels.values.any { it.mode is BackendMode.Vpn }
            val known = if (running) ours + vpnState.networks else ours
            val stillUp = known intersect vpnState.networks
            return VpnOwnership(stillUp, otherActive = (vpnState.networks - stillUp).isNotEmpty())
        }
    }

    companion object {
        private const val CAPTIVE_PORTAL_CLEAR_CONFIRM_MS = 8_000L
        private const val NO_INTERNET_CONFIRM_MS = 8_000L
        private const val STARTUP_SETTLE_MS = 2_000L
        private const val NETWORK_IDENTITY_SETTLE_MS = 500L
        private const val ANDROID_AUTO_SETTLE_MS = 30_000L
        private const val LOCAL_WIFI_LOSS_GRACE_MS = 15_000L
        private const val BLUETOOTH_CAR_GRACE_MS = 60_000L

        // Longer than the Bluetooth grace: a head unit that flapped retries on its own clock,
        // and the tunnel restarting in between is the failure itself. The cost is tunnels
        // staying off for three minutes after Android Auto ends.
        private const val ANDROID_AUTO_PROJECTION_GRACE_MS = 180_000L
        private const val DIAGNOSTIC_LOG_MS = 30_000L
    }
}
