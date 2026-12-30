package com.zaneschepke.networkmonitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.system.OsConstants
import co.touchlab.kermit.Logger
import com.zaneschepke.networkmonitor.AndroidNetworkMonitor.WifiDetectionMethod.DEFAULT
import com.zaneschepke.networkmonitor.AndroidNetworkMonitor.WifiDetectionMethod.LEGACY
import com.zaneschepke.networkmonitor.AndroidNetworkMonitor.WifiDetectionMethod.ROOT
import com.zaneschepke.networkmonitor.AndroidNetworkMonitor.WifiDetectionMethod.SHIZUKU
import com.zaneschepke.networkmonitor.model.LinkPropertiesSnapshot
import com.zaneschepke.networkmonitor.shizuku.ShizukuShell
import com.zaneschepke.networkmonitor.util.EXTRA_ACTIVE_LOCAL_ONLY_IFACES
import com.zaneschepke.networkmonitor.util.EXTRA_ACTIVE_TETHER_IFACES
import com.zaneschepke.networkmonitor.util.TETHER_STATE_CHANGED_ACTION
import com.zaneschepke.networkmonitor.util.getLegacySecurityType
import com.zaneschepke.networkmonitor.util.getWifiSecurityType
import com.zaneschepke.networkmonitor.util.getWifiSsidAndBssid
import com.zaneschepke.networkmonitor.util.hasRequiredLocationPermissions
import com.zaneschepke.networkmonitor.util.isAirplaneModeOn
import com.zaneschepke.networkmonitor.util.isLocalClientWifi
import com.zaneschepke.networkmonitor.util.isLocationServicesEnabled
import com.zaneschepke.networkmonitor.util.looksLikeServedOrLocalEthernet
import com.zaneschepke.networkmonitor.util.looksLikeServedOrLocalWifi
import java.net.Inet6Address
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private val log = Logger.withTag("AndroidNetworkMonitor")

class AndroidNetworkMonitor(
    private val appContext: Context,
    private val configurationListener: ConfigurationListener,
    private val applicationScope: CoroutineScope,
) : NetworkMonitor {

    interface ConfigurationListener {
        val detectionMethod: Flow<WifiDetectionMethod>

        /** Report a Wi-Fi Android routes around for lack of internet as mobile data. */
        val wifiWithoutInternetAsMobile: Flow<Boolean>

        // maybe this shouldn't just be a string result
        suspend fun runRootShellCommand(cmd: String): String?
    }

    companion object {
        const val LOCATION_SERVICES_FILTER: String = "android.location.PROVIDERS_CHANGED"
        const val ANDROID_UNKNOWN_SSID: String = "<unknown ssid>"
        const val ANDROID_UNKNOWN_BSSID: String = "02:00:00:00:00:00"
        const val WIFI_INFO_SHELL_COMMAND = "cmd wifi status"
        const val SHELL_COMMAND_TIMEOUT_MS = 2_000L

        // Wi-Fi addresses start tentative, and Android sends no update when only
        // the flags change, so the address would look tentative for the whole connection
        private const val IPV6_RELOG_MS = 30_000L

        private val UNUSABLE_ADDRESS_FLAGS =
            OsConstants.IFA_F_DEPRECATED or OsConstants.IFA_F_DADFAILED
    }

    enum class WifiDetectionMethod(val value: Int) {
        DEFAULT(0),
        LEGACY(1),
        ROOT(2),
        SHIZUKU(3);

        companion object {
            fun fromValue(value: Int): WifiDetectionMethod =
                entries.find { it.value == value } ?: DEFAULT
        }

        fun needsLocationPermissions(): Boolean {
            return this == DEFAULT || this == LEGACY
        }
    }

    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager?
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager?
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager?

    private val permissionsChangedFlow = MutableStateFlow(false)

    private val airplaneModeState = MutableStateFlow(appContext.isAirplaneModeOn())
    private val activeCellularNetworks =
        MutableStateFlow<Map<Network, NetworkCapabilities>>(emptyMap())

    private val needsUnderlyingWifiFallback: Boolean by lazy {
        val manufacturer = Build.MANUFACTURER.lowercase()
        val brand = Build.BRAND.lowercase()

        val problematic =
            setOf(
                // Vivo family
                "vivo",
                "iqoo",
                // OPPO family
                "oppo",
                "realme",
                "oneplus",
                // Xiaomi family
                "xiaomi",
                "redmi",
                "poco",
                "blackshark",
                // Honor
                "honor",
                // Samsung
                "samsung",
            )

        manufacturer in problematic || brand in problematic
    }

    private val locationServicesFlow: Flow<Unit> = callbackFlow {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == LOCATION_SERVICES_FILTER) {
                        val enabled = locationManager?.isLocationServicesEnabled() ?: false
                        log.d { "Location services changed: $enabled" }

                        if (
                            connectivityStateFlow.replayCache
                                .firstOrNull()
                                ?.locationServicesEnabled != enabled
                        ) {
                            log.d { "Location services changed, restarting flows" }
                            permissionsChangedFlow.update { !permissionsChangedFlow.value }
                        }
                    }
                }
            }

        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Context.RECEIVER_EXPORTED
            } else 0

        appContext.registerReceiver(receiver, IntentFilter(LOCATION_SERVICES_FILTER), flags)
        awaitClose { appContext.unregisterReceiver(receiver) }
    }

    private fun invalidateRadiosExceptEthernet() {
        lastKnownActiveNetwork.update { current ->
            if (current is ActiveNetwork.Ethernet) current else ActiveNetwork.Disconnected()
        }
    }

    private val airplaneModeReceiverFlow: Flow<Boolean> = callbackFlow {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == Intent.ACTION_AIRPLANE_MODE_CHANGED) {
                        val isOn = intent.getBooleanExtra("state", false)
                        log.d { "Airplane mode changed: $isOn" }
                        if (isOn) {
                            activeCellularNetworks.value = emptyMap()
                            invalidateRadiosExceptEthernet()
                        }
                        airplaneModeState.update { isOn }
                    }
                }
            }

        val flags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Context.RECEIVER_EXPORTED
            } else 0

        appContext.registerReceiver(
            receiver,
            IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED),
            flags,
        )
        awaitClose { appContext.unregisterReceiver(receiver) }
    }

    init {
        applicationScope.launch { locationServicesFlow.collect() }
        applicationScope.launch { airplaneModeReceiverFlow.collect() }

        // Set initial airplane mode state
        airplaneModeState.update { appContext.isAirplaneModeOn() }
    }

    // tracking to prevent races that occur when VPN is first activated and to prevent redundant
    // location queries in all detection modes
    private val lastKnownActiveNetwork =
        MutableStateFlow<ActiveNetwork>(ActiveNetwork.Disconnected())

    private data class WifiDetails(val ssid: String, val bssid: String)

    private fun parseWifiStatusOutput(output: String): WifiDetails {
        val ssidRegex = Regex("""(?i)connected to\s*"([^"]+)"""")
        val bssidRegex = Regex("""(?i)BSSID:\s*([a-fA-F0-9:]{17})""")

        val ssidMatch = ssidRegex.find(output)
        val bssidMatch = bssidRegex.find(output)

        val ssid =
            ssidMatch
                ?.groupValues
                ?.get(1)
                // Removes all whitespaces and newlines
                ?.trim { it.isWhitespace() || it == '\\' }
                ?.ifBlank { ANDROID_UNKNOWN_SSID } ?: ANDROID_UNKNOWN_SSID

        val bssid =
            bssidMatch
                ?.groupValues
                ?.get(1)
                ?.trim { it.isWhitespace() || it == '\\' }
                ?.ifBlank { ANDROID_UNKNOWN_BSSID } ?: ANDROID_UNKNOWN_BSSID

        return WifiDetails(ssid, bssid.uppercase())
    }

    private val privateDnsFlow: Flow<PrivateDnsSettings> = callbackFlow {
        val contentResolver = appContext.contentResolver

        val modeUri = Settings.Global.getUriFor("private_dns_mode")
        val specifierUri = Settings.Global.getUriFor("private_dns_specifier")

        val observer =
            object : ContentObserver(null) {
                override fun onChange(selfChange: Boolean) {
                    trySend(getCurrentPrivateDnsSettings())
                }
            }

        contentResolver.registerContentObserver(modeUri, false, observer)
        contentResolver.registerContentObserver(specifierUri, false, observer)

        // initial value
        trySend(getCurrentPrivateDnsSettings())

        awaitClose { contentResolver.unregisterContentObserver(observer) }
    }

    private data class PrivateDnsSettings(val mode: PrivateDnsMode, val hostname: String?)

    private fun getCurrentPrivateDnsSettings(): PrivateDnsSettings {
        val mode = appContext.privateDnsMode()

        val hostname =
            Settings.Global.getString(appContext.contentResolver, "private_dns_specifier")

        return PrivateDnsSettings(mode, hostname)
    }

    private fun getDnsServers(network: Network?): List<String> {
        if (network == null) return emptyList()
        val linkProperties = connectivityManager?.getLinkProperties(network) ?: return emptyList()
        return linkProperties.dnsServers.mapNotNull { it.hostAddress }
    }

    // Null when there is nothing to read, which is not the same as a network without IPv6
    fun hasIpv6Support(network: Network?, activeNetwork: ActiveNetwork): Boolean? {
        if (network == null || activeNetwork is ActiveNetwork.Disconnected) return null

        val lp = connectivityManager?.getLinkProperties(network) ?: return null

        // A usable global address, ULA only networks cannot reach a public AAAA
        val hasGlobalIpv6 =
            lp.linkAddresses.any {
                val addr = it.address
                addr is Inet6Address &&
                    !addr.isLinkLocalAddress &&
                    !addr.isLoopbackAddress &&
                    !addr.isMulticastAddress &&
                    !addr.isSiteLocalAddress &&
                    !addr.isUniqueLocal() &&
                    it.flags and UNUSABLE_ADDRESS_FLAGS == 0
            }

        // A missing gateway is stored as "::", so check the destination family instead
        val hasIpv6DefaultRoute =
            lp.routes.any { route ->
                route.isDefaultRoute && route.destination.address is Inet6Address
            }

        // NAT64 networks always have both, the prefix alone adds nothing
        val hasIpv6 = hasGlobalIpv6 && hasIpv6DefaultRoute
        logIpv6Reading(lp, hasIpv6, hasIpv6DefaultRoute)
        return hasIpv6
    }

    @Volatile private var lastIpv6Reading: String? = null
    @Volatile private var lastIpv6LogAt = 0L

    // Kinds and flags only, users share these logs
    private fun logIpv6Reading(lp: LinkProperties, hasIpv6: Boolean, hasDefaultRoute: Boolean) {
        val addresses =
            lp.linkAddresses
                .filter { it.address is Inet6Address }
                .joinToString { la ->
                    val addr = la.address as Inet6Address
                    val kind =
                        when {
                            addr.isLinkLocalAddress -> "link-local"
                            addr.isUniqueLocal() || addr.isSiteLocalAddress -> "local"
                            else -> "global"
                        }
                    "$kind flags=0x${la.flags.toString(16)}"
                }
        val v6Routes = lp.routes.count { it.destination.address is Inet6Address }
        val nat64 = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && lp.nat64Prefix != null
        val reading =
            "${lp.interfaceName}: ipv6=$hasIpv6 defaultRoute=$hasDefaultRoute " +
                "v6Routes=$v6Routes nat64=$nat64 addresses=[$addresses]"
        val now = SystemClock.elapsedRealtime()
        if (reading == lastIpv6Reading && now - lastIpv6LogAt < IPV6_RELOG_MS) return
        lastIpv6Reading = reading
        lastIpv6LogAt = now
        log.i { "IPv6 reading ${reading}" }
    }

    private fun Inet6Address.isUniqueLocal(): Boolean = (address[0].toInt() and 0xfe) == 0xfc

    @OptIn(ExperimentalCoroutinesApi::class)
    private val defaultNetworkFlow: Flow<TransportEvent> =
        combine(configurationListener.detectionMethod, permissionsChangedFlow) { detectionMethod, _
                ->
                detectionMethod
            }
            .flatMapLatest { detectionMethod ->
                callbackFlow {
                    val defaultNetworkCallback =
                        if (
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                                detectionMethod == DEFAULT &&
                                appContext.hasRequiredLocationPermissions()
                        ) {
                            object :
                                ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                                override fun onAvailable(network: Network) {
                                    log.d { "Default onAvailable: $network" }
                                }

                                override fun onLost(network: Network) {
                                    trySend(TransportEvent.Lost(network))
                                }

                                override fun onCapabilitiesChanged(
                                    network: Network,
                                    caps: NetworkCapabilities,
                                ) {
                                    trySend(TransportEvent.CapabilitiesChanged(network, caps))
                                }
                            }
                        } else {
                            object : ConnectivityManager.NetworkCallback() {
                                override fun onAvailable(network: Network) {
                                    log.d { "Default onAvailable: $network" }
                                }

                                override fun onLost(network: Network) {
                                    trySend(TransportEvent.Lost(network))
                                }

                                override fun onCapabilitiesChanged(
                                    network: Network,
                                    caps: NetworkCapabilities,
                                ) {
                                    trySend(TransportEvent.CapabilitiesChanged(network, caps))
                                }
                            }
                        }
                    connectivityManager?.registerDefaultNetworkCallback(defaultNetworkCallback)

                    trySend(
                        TransportEvent.Permissions(
                            Permissions(
                                locationManager?.isLocationServicesEnabled() ?: false,
                                appContext.hasRequiredLocationPermissions(),
                            ),
                        ),
                    )

                    awaitClose {
                        connectivityManager?.unregisterNetworkCallback(defaultNetworkCallback)
                    }
                }
            }

    @OptIn(ExperimentalCoroutinesApi::class)
    // Keyed on airplaneModeState in addition to detectionMethod: an airplane-mode transition
    // tears down and re-registers the Wi-Fi network callback below, and Android evaluates all
    // currently-matching networks immediately on a fresh registerNetworkCallback
    private val wifiFlow: Flow<TransportEvent> =
        combine(configurationListener.detectionMethod, permissionsChangedFlow, airplaneModeState) {
                detectionMethod,
                _,
                _ ->
                detectionMethod
            }
            .flatMapLatest { detectionMethod -> createWifiNetworkCallbackFlow(detectionMethod) }
            // combine() emits nothing until every flow has. Associated to a local-only Wi-Fi
            // (like wireless Android Auto), the callback flow may never emit, so we seed once here.
            .onStart { emit(TransportEvent.Unknown) }

    private fun createWifiNetworkCallbackFlow(
        detectionMethod: WifiDetectionMethod,
    ): Flow<TransportEvent> = callbackFlow {
        // Caps are retained so a later link property update can re-emit them. Emitting
        // LinkPropertiesChanged on its own replaces the capabilities event, and the selector
        // then treats the client network as gone.
        val reportedClientWifi = mutableMapOf<Network, NetworkCapabilities>()

        val onAvailable: (Network) -> Unit = { network ->
            // ignore onAvailable has it doesn't contain detailed network information in
            // capabilities
            log.d { "WiFi onAvailable: $network" }
        }
        val onLost: (Network) -> Unit = { network ->
            val wasClient = synchronized(reportedClientWifi) { reportedClientWifi.remove(network) }
            if (wasClient == null) {
                log.d { "Ignoring lost served/local Wi-Fi ${network}" }
            } else {
                log.d { "WiFi onLost: $network" }
                if (airplaneModeState.value) invalidateRadiosExceptEthernet()
                trySend(TransportEvent.Lost(network))
            }
        }
        val onCapabilitiesChanged: (Network, NetworkCapabilities) -> Unit = { network, caps ->
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                if (isServedOrLocalWifi(network, caps)) {
                    val wasClient =
                        synchronized(reportedClientWifi) { reportedClientWifi.remove(network) }
                    log.i {
                        // caps.toString() can carry the SSID, and users share logs
                        "Ignoring served/local Wi-Fi ${network} internet=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)} wasClient=${wasClient != null}"
                    }
                    if (wasClient != null) trySend(TransportEvent.Lost(network))
                } else {
                    val snapshot = NetworkCapabilities(caps)
                    synchronized(reportedClientWifi) { reportedClientWifi[network] = snapshot }
                    trySend(TransportEvent.CapabilitiesChanged(network, snapshot))
                }
            }
        }

        val onLinkPropertiesChanged: (Network, LinkProperties) -> Unit = { network, _ ->
            val caps = synchronized(reportedClientWifi) { reportedClientWifi[network] }
            if (caps != null) {
                // VPN on and airplane mode transitions update routes and DNS on the
                // underlay. Refresh link properties without dropping the capabilities event.
                trySend(TransportEvent.CapabilitiesChanged(network, caps))
            }
        }

        val wifiCallback =
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    detectionMethod == DEFAULT &&
                    appContext.hasRequiredLocationPermissions()
            ) {
                object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                    override fun onAvailable(network: Network) = onAvailable(network)

                    override fun onLost(network: Network) = onLost(network)

                    override fun onCapabilitiesChanged(
                        network: Network,
                        caps: NetworkCapabilities,
                    ) = onCapabilitiesChanged(network, caps)

                    override fun onLinkPropertiesChanged(
                        network: Network,
                        linkProperties: LinkProperties,
                    ) = onLinkPropertiesChanged(network, linkProperties)
                }
            } else {
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = onAvailable(network)

                    override fun onLost(network: Network) = onLost(network)

                    override fun onCapabilitiesChanged(
                        network: Network,
                        caps: NetworkCapabilities,
                    ) = onCapabilitiesChanged(network, caps)

                    override fun onLinkPropertiesChanged(
                        network: Network,
                        linkProperties: LinkProperties,
                    ) = onLinkPropertiesChanged(network, linkProperties)
                }
            }

        val request =
            NetworkRequest.Builder()
                .apply { addTransportType(NetworkCapabilities.TRANSPORT_WIFI) }
                .build()

        connectivityManager?.registerNetworkCallback(request, wifiCallback)

        // Airplane-mode changes re-register this callback. We dp not emit Unknown first as that
        // replaces a live client network until Android fires the new callbacks, and the
        // selector publishes a disconnect so we seed from the current client network instead, and
        // emit Unknown only when there is nothing to keep.
        if (synchronized(reportedClientWifi) { reportedClientWifi.isEmpty() }) {
            val seeded = findUnderlyingWifi()
            if (seeded != null) {
                val (network, caps) = seeded
                val snapshot = NetworkCapabilities(caps)
                synchronized(reportedClientWifi) { reportedClientWifi[network] = snapshot }
                trySend(TransportEvent.CapabilitiesChanged(network, snapshot))
            } else if (wifiManager?.isWifiEnabled != true || !isWifiClientAssociated()) {
                // Radio is down. Emit immediately so a re-register cannot keep a stale client.
                // If the client is still associated, wait for the callback instead of publishing
                // Unknown over a network that is still there.
                trySend(TransportEvent.Unknown)
            }
        }

        awaitClose {
            runCatching { connectivityManager?.unregisterNetworkCallback(wifiCallback) }
                .onFailure { log.e(it) { "Error unregistering WiFi network callback" } }
        }
    }

    private val cellularFlow: Flow<TransportEvent> = callbackFlow {
        val onAvailable: (Network) -> Unit = { network ->
            log.d { "Cellular onAvailable: $network" }
            val caps = connectivityManager?.getNetworkCapabilities(network)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                activeCellularNetworks.update { it + (network to caps) }
                trySend(TransportEvent.CapabilitiesChanged(network, caps))
            }
        }

        val onLost: (Network) -> Unit = { network ->
            log.d { "Cellular onLost: $network" }
            activeCellularNetworks.update { it - network }
            trySend(TransportEvent.Lost(network))
        }

        val onCapabilitiesChanged: (Network, NetworkCapabilities) -> Unit = { network, caps ->
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                activeCellularNetworks.update { it + (network to caps) }
                trySend(TransportEvent.CapabilitiesChanged(network, caps))
            }
        }

        // IPv6 address and route usually land after the network is up (RA, NAT64 discovery), so
        // refresh link properties without a capabilities change.
        val onLinkPropertiesChanged: (Network) -> Unit = { network ->
            activeCellularNetworks.value[network]?.let { caps ->
                trySend(TransportEvent.CapabilitiesChanged(network, caps))
            }
        }

        val cellularCallback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onAvailable(network)

                override fun onLost(network: Network) = onLost(network)

                override fun onCapabilitiesChanged(
                    network: Network,
                    caps: NetworkCapabilities,
                ) = onCapabilitiesChanged(network, caps)

                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: LinkProperties,
                ) = onLinkPropertiesChanged(network)
            }

        val request =
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .build()

        connectivityManager?.registerNetworkCallback(request, cellularCallback)

        awaitClose {
            runCatching { connectivityManager?.unregisterNetworkCallback(cellularCallback) }
                .onFailure { log.e(it) { "Error unregistering cellular network callback" } }
        }
    }
        .onStart { emit(TransportEvent.Unknown) }

    private val ethernetFlow: Flow<TransportEvent> = callbackFlow {
        // Ethernet with internet that was published, so local-only networks never replace it
        val reportedEthernet = mutableMapOf<Network, NetworkCapabilities>()

        val onAvailable: (Network) -> Unit = { network ->
            log.d { "Ethernet onAvailable: $network" }
        }
        val onLost: (Network) -> Unit = { network ->
            val wasReported = synchronized(reportedEthernet) { reportedEthernet.remove(network) }
            if (wasReported == null) {
                log.d { "Ignoring lost served/local Ethernet ${network}" }
            } else {
                log.d { "Ethernet onLost: $network" }
                trySend(TransportEvent.Lost(network))
            }
        }
        val onCapabilitiesChanged: (Network, NetworkCapabilities) -> Unit = { network, caps ->
            if (isServedOrLocalEthernet(network, caps)) {
                val wasReported =
                    synchronized(reportedEthernet) { reportedEthernet.remove(network) }
                log.i {
                    "Ignoring served/local Ethernet ${network} internet=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)} wasReported=${wasReported != null} caps=${caps}"
                }
                if (wasReported != null) trySend(TransportEvent.Lost(network))
            } else {
                log.d { "Ethernet onCapabilitiesChanged: $network" }
                val snapshot = NetworkCapabilities(caps)
                synchronized(reportedEthernet) { reportedEthernet[network] = snapshot }
                trySend(TransportEvent.CapabilitiesChanged(network, snapshot))
            }
        }

        // Refresh link properties (IPv6 address and route) without a capabilities change
        val onLinkPropertiesChanged: (Network) -> Unit = { network ->
            synchronized(reportedEthernet) { reportedEthernet[network] }
                ?.let { caps -> trySend(TransportEvent.CapabilitiesChanged(network, caps)) }
        }

        val ethernetCallback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onAvailable(network)

                override fun onLost(network: Network) = onLost(network)

                override fun onCapabilitiesChanged(
                    network: Network,
                    caps: NetworkCapabilities,
                ) = onCapabilitiesChanged(network, caps)

                override fun onLinkPropertiesChanged(
                    network: Network,
                    linkProperties: LinkProperties,
                ) = onLinkPropertiesChanged(network)
            }

        val request =
            NetworkRequest.Builder()
                .apply { addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET) }
                .build()

        connectivityManager?.registerNetworkCallback(request, ethernetCallback)

        awaitClose {
            runCatching { connectivityManager?.unregisterNetworkCallback(ethernetCallback) }
                .onFailure { log.e(it) { "Error unregistering ethernet network callback" } }
        }
    }
        .onStart { emit(TransportEvent.Unknown) }

    /**
     * Local-only client Wi-Fi, on its own callback so nothing here can reach the underlay
     * selection above. The request drops the NOT_RESTRICTED and TRUSTED capabilities a
     * [NetworkRequest] requires by default, since a head unit network need not carry either, and
     * keeps NOT_VPN. Served and P2P networks are filtered out before any name is
     * read, and the caller still has to trust the network explicitly.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    override val localClientWifiFlow: StateFlow<List<LocalClientWifi>> =
        combine(configurationListener.detectionMethod, permissionsChangedFlow, airplaneModeState) {
                detectionMethod,
                _,
                _ ->
                detectionMethod
            }
            .flatMapLatest { detectionMethod -> createLocalClientWifiFlow(detectionMethod) }
            .stateIn(
                scope = applicationScope,
                started = SharingStarted.Eagerly,
                initialValue = emptyList(),
            )

    private fun createLocalClientWifiFlow(
        detectionMethod: WifiDetectionMethod,
    ): Flow<List<LocalClientWifi>> =
        callbackFlow<List<Pair<Network, NetworkCapabilities>>> {
            // Every Wi-Fi the callback has seen, so a link property update can re-decide one
            // whose interface name was not known when its capabilities arrived
            val seen = mutableMapOf<Network, NetworkCapabilities>()

            // Privacy-safe diagnostics: shapes and whether an identity was readable, never the
            // SSID or BSSID itself. Logged only when the picture changes, not on signal updates.
            var lastDiagnostic: String? = null

            fun describe(network: Network, caps: NetworkCapabilities): String {
                val traits = wifiTraits(network, caps)
                val (ssid, bssid) = caps.getWifiSsidAndBssid()
                fun cap(c: Int) = caps.hasCapability(c)
                return "net=$network iface=${traits?.interfaceName} " +
                    "internet=${cap(NetworkCapabilities.NET_CAPABILITY_INTERNET)} " +
                    "validated=${cap(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} " +
                    "foreground=${cap(NetworkCapabilities.NET_CAPABILITY_FOREGROUND)} " +
                    "notRestricted=${cap(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)} " +
                    "trustedCap=${cap(NetworkCapabilities.NET_CAPABILITY_TRUSTED)} " +
                    "notVpn=${cap(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)} " +
                    "captive=${cap(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)} " +
                    "local=${traits?.hasLocalNetwork} headUnit=${traits?.hasHeadUnit} " +
                    "p2p=${traits?.hasWifiP2p} ssidKnown=${ssid != ANDROID_UNKNOWN_SSID} " +
                    "bssidKnown=${bssid != ANDROID_UNKNOWN_BSSID} " +
                    "candidate=${isLocalClientWifiNetwork(network, caps)}"
            }

            fun publish() {
                val all = synchronized(seen) { seen.map { it.key to it.value } }
                val candidates =
                    all.filter { (network, caps) -> isLocalClientWifiNetwork(network, caps) }
                        .sortedBy { it.first.toString() }
                val diagnostic =
                    "AADIAG wifi seen=${all.size} candidates=${candidates.size} [" +
                        all.sortedBy { it.first.toString() }
                            .joinToString("; ") { (n, c) -> describe(n, c) } +
                        "]"
                if (diagnostic != lastDiagnostic) {
                    lastDiagnostic = diagnostic
                    log.i { diagnostic }
                }
                trySend(candidates)
            }

            val onLost: (Network) -> Unit = { network ->
                synchronized(seen) { seen.remove(network) }
                publish()
            }
            val onCapabilitiesChanged: (Network, NetworkCapabilities) -> Unit =
                { network, caps ->
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        synchronized(seen) { seen[network] = NetworkCapabilities(caps) }
                        publish()
                    }
                }
            val onLinkPropertiesChanged: (Network, LinkProperties) -> Unit = { network, _ ->
                if (synchronized(seen) { network in seen }) publish()
            }

            val callback =
                if (
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        detectionMethod == DEFAULT &&
                        appContext.hasRequiredLocationPermissions()
                ) {
                    object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                        override fun onLost(network: Network) = onLost(network)

                        override fun onCapabilitiesChanged(
                            network: Network,
                            caps: NetworkCapabilities,
                        ) = onCapabilitiesChanged(network, caps)

                        override fun onLinkPropertiesChanged(
                            network: Network,
                            linkProperties: LinkProperties,
                        ) = onLinkPropertiesChanged(network, linkProperties)
                    }
                } else {
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onLost(network: Network) = onLost(network)

                        override fun onCapabilitiesChanged(
                            network: Network,
                            caps: NetworkCapabilities,
                        ) = onCapabilitiesChanged(network, caps)

                        override fun onLinkPropertiesChanged(
                            network: Network,
                            linkProperties: LinkProperties,
                        ) = onLinkPropertiesChanged(network, linkProperties)
                    }
                }

            val request =
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
                    .build()

            // A re-register must not keep a network that went away while unregistered.
            // Android then reports every currently matching network.
            publish()
            val locationInfo =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    detectionMethod == DEFAULT &&
                    appContext.hasRequiredLocationPermissions()
            log.i {
                "AADIAG register local wifi callback method=$detectionMethod " +
                    "locationPermissions=${appContext.hasRequiredLocationPermissions()} " +
                    "locationInfoFlag=$locationInfo sdk=${Build.VERSION.SDK_INT} " +
                    "allNetworks=${connectivityManager?.allNetworks?.size} " +
                    "allWifi=" +
                    connectivityManager?.allNetworks?.count {
                        connectivityManager
                            ?.getNetworkCapabilities(it)
                            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                    }
            }
            // A listen without NOT_RESTRICTED should be allowed, but if a build enforces the
            // restricted-network permission here, fall back to the default request instead of
            // letting the flow die silently
            runCatching { connectivityManager?.registerNetworkCallback(request, callback) }
                .onFailure { error ->
                    log.e(error) { "AADIAG broad local wifi register failed, using default" }
                    runCatching {
                        connectivityManager?.registerNetworkCallback(
                            NetworkRequest.Builder()
                                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                                .build(),
                            callback,
                        )
                    }
                        .onFailure { log.e(it) { "AADIAG default local wifi register failed" } }
                }

            awaitClose {
                runCatching { connectivityManager?.unregisterNetworkCallback(callback) }
                    .onFailure { log.e(it) { "Error unregistering local Wi-Fi callback" } }
            }
            }
            .conflate()
            // Capabilities also change with signal strength, and the root and Shizuku readers
            // run a shell command, so only identity changes are worth resolving again
            .distinctUntilChangedBy { candidates ->
                candidates.map { (network, caps) ->
                    val (ssid, bssid) = caps.getWifiSsidAndBssid()
                    listOf(
                        network.toString(),
                        ssid,
                        bssid,
                        caps
                            .hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                            .toString(),
                    )
                }
            }
            .map { candidates ->
                candidates.map { (network, caps) ->
                    val details = getLocalWifiDetails(detectionMethod, caps, network)
                    LocalClientWifi(
                        ssid = details.ssid,
                        bssid = details.bssid.uppercase(),
                        networkId = network.toString(),
                        captivePortal =
                            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
                    )
                }
            }

    /**
     * The capabilities of the network itself first, when they carry either half of the identity.
     * The shared reader falls back to the primary station, which on a dual station device is a
     * different network, and it does so whenever one half is redacted. That fallback, and the
     * legacy, root and Shizuku readers, can still only name the primary station.
     */
    private suspend fun getLocalWifiDetails(
        detectionMethod: WifiDetectionMethod,
        caps: NetworkCapabilities,
        network: Network,
    ): WifiDetails {
        if (detectionMethod == DEFAULT) {
            val (ssid, bssid) = caps.getWifiSsidAndBssid()
            if (ssid != ANDROID_UNKNOWN_SSID || bssid != ANDROID_UNKNOWN_BSSID) {
                return WifiDetails(ssid, bssid.uppercase())
            }
        }
        return getWifiDetailsByDetectionMethod(detectionMethod, caps, network)
    }

    private suspend fun getWifiDetailsByDetectionMethod(
        detectionMethod: WifiDetectionMethod?,
        networkCapabilities: NetworkCapabilities?,
        network: Network?,
    ): WifiDetails {
        val method = detectionMethod ?: DEFAULT
        return try {
                when (method) {
                    DEFAULT -> {
                        // Capabilities carry no SSID without the location flag, which is
                        // omitted when location permission is missing. A redacted pair must not
                        // block a direct read once permission is granted.
                        val fromCaps = networkCapabilities?.getWifiSsidAndBssid()
                        val resolved =
                            if (
                                fromCaps != null &&
                                    fromCaps.first != ANDROID_UNKNOWN_SSID &&
                                    fromCaps.second != ANDROID_UNKNOWN_BSSID
                            ) {
                                fromCaps
                            } else if (appContext.hasRequiredLocationPermissions()) {
                                wifiManager?.getWifiSsidAndBssid()
                            } else {
                                null
                            }
                        val (ssid, bssid) =
                            resolved ?: (ANDROID_UNKNOWN_SSID to ANDROID_UNKNOWN_BSSID)
                        WifiDetails(ssid, bssid.uppercase())
                    }
                    LEGACY -> {
                        // LEGACY mode intentionally does a fresh location-based query because cache
                        // is now handled in buildWifiNetwork
                        log.d { "Triggering new location ping for SSID and BSSID (LEGACY mode)" }
                        val (ssid, bssid) =
                            wifiManager?.getWifiSsidAndBssid()
                                ?: (ANDROID_UNKNOWN_SSID to ANDROID_UNKNOWN_BSSID)
                        WifiDetails(ssid, bssid)
                    }
                    ROOT,
                    SHIZUKU -> {
                        val raw =
                            withTimeoutOrNull(SHELL_COMMAND_TIMEOUT_MS.milliseconds) {
                                if (method == ROOT) {
                                    configurationListener.runRootShellCommand(
                                        WIFI_INFO_SHELL_COMMAND,
                                    )
                                } else {
                                    ShizukuShell(applicationScope)
                                        .singleResponseCommand(WIFI_INFO_SHELL_COMMAND)
                                }
                            } ?: ""
                        parseWifiStatusOutput(raw)
                    }
                }
            } catch (e: Exception) {
                log.e(e) { "Failed to get WiFi details with method: ${method.name}" }
                WifiDetails(ANDROID_UNKNOWN_SSID, ANDROID_UNKNOWN_BSSID)
            }
            .also {
                // Users share logs, so only whether the identity was readable
                log.d {
                    "Current WiFi details via ${method.name}: " +
                        "ssidKnown=${it.ssid != ANDROID_UNKNOWN_SSID} " +
                        "bssidKnown=${it.bssid != ANDROID_UNKNOWN_BSSID}"
                }
            }
    }

    /**
     * Whether Android sends traffic over mobile data while this Wi-Fi stays associated, as when the
     * Wi-Fi lost its internet validation or Android rates it low quality. Without a VPN the default
     * network shows it directly. With one the default is the VPN, so the network Android would pick
     * without it is used. Before Android 12, a Wi-Fi without validated internet next to a validated
     * mobile network stands in. Captive portals keep their own handling.
     */
    private fun isWifiBypassedForCellular(
        network: Network,
        caps: NetworkCapabilities,
        defaultNetwork: Network?,
        defaultCaps: NetworkCapabilities?,
        physicalDefault: PhysicalDefault?,
        isVpnActive: Boolean,
    ): Boolean {
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)) return false
        if (!isVpnActive && defaultNetwork != null && defaultCaps != null) {
            return defaultNetwork != network &&
                defaultCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
        }
        if (physicalDefault != null) {
            return physicalDefault.network != network && physicalDefault.isCellular
        }
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            activeCellularNetworks.value.values.any { hasValidatedInternet(it) }
    }

    private fun hasValidatedInternet(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            hasNotSuspended(caps)
    }

    @Suppress("DEPRECATION")
    private fun isWifiClientAssociated(): Boolean {
        val info = wifiManager?.connectionInfo ?: return false
        if (info.networkId != -1) return true
        return when (info.supplicantState) {
            SupplicantState.COMPLETED,
            SupplicantState.ASSOCIATED,
            SupplicantState.FOUR_WAY_HANDSHAKE,
            SupplicantState.GROUP_HANDSHAKE -> true
            else -> false
        }
    }

    /** Active tethered iface names from the sticky tethering broadcast. */
    private fun tetheredInterfaceNames(): Set<String> {
        val filter = IntentFilter(TETHER_STATE_CHANGED_ACTION)
        val intent =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(null, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(null, filter)
            } ?: return emptySet()
        return stringListExtra(intent, EXTRA_ACTIVE_TETHER_IFACES).toSet() +
            stringListExtra(intent, EXTRA_ACTIVE_LOCAL_ONLY_IFACES)
    }

    private fun stringListExtra(intent: Intent, key: String): List<String> {
        intent.getStringArrayListExtra(key)?.let {
            return it
        }
        return intent.getStringArrayExtra(key)?.toList().orEmpty()
    }

    private data class WifiTraits(
        val interfaceName: String?,
        val hasLocalNetwork: Boolean,
        val hasHeadUnit: Boolean,
        val hasWifiP2p: Boolean,
        val hasInternet: Boolean,
        val tetheredIfaces: Set<String>,
    )

    private fun wifiTraits(network: Network, caps: NetworkCapabilities): WifiTraits? {
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null

        return WifiTraits(
            interfaceName = connectivityManager?.getLinkProperties(network)?.interfaceName,
            hasLocalNetwork =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK),
            hasHeadUnit =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_HEAD_UNIT),
            hasWifiP2p =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_WIFI_P2P),
            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            tetheredIfaces = tetheredInterfaceNames(),
        )
    }

    private fun isServedOrLocalWifi(network: Network, caps: NetworkCapabilities): Boolean {
        val traits = wifiTraits(network, caps) ?: return false
        return looksLikeServedOrLocalWifi(
            interfaceName = traits.interfaceName,
            hasLocalNetwork = traits.hasLocalNetwork,
            hasHeadUnit = traits.hasHeadUnit,
            hasWifiP2p = traits.hasWifiP2p,
            hasInternet = traits.hasInternet,
            tetheredIfaces = traits.tetheredIfaces,
        )
    }

    private fun isLocalClientWifiNetwork(network: Network, caps: NetworkCapabilities): Boolean {
        val traits = wifiTraits(network, caps) ?: return false
        return isLocalClientWifi(
            interfaceName = traits.interfaceName,
            hasLocalNetwork = traits.hasLocalNetwork,
            hasHeadUnit = traits.hasHeadUnit,
            hasWifiP2p = traits.hasWifiP2p,
            hasInternet = traits.hasInternet,
            tetheredIfaces = traits.tetheredIfaces,
        )
    }

    private fun isServedOrLocalEthernet(network: Network, caps: NetworkCapabilities): Boolean {
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return false
        return looksLikeServedOrLocalEthernet(
            interfaceName = connectivityManager?.getLinkProperties(network)?.interfaceName,
            hasLocalNetwork =
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_LOCAL_NETWORK),
            tetheredIfaces = tetheredInterfaceNames(),
        )
    }

    @Suppress("DEPRECATION")
    private fun findUnderlyingWifi(): Pair<Network, NetworkCapabilities>? {
        val cm = connectivityManager ?: return null
        // If we're not connected to Wi-Fi as a client, any TRANSPORT_WIFI network below can
        // only be a hotspot/AP interface the phone is serving
        if (!isWifiClientAssociated()) return null

        return cm.allNetworks.firstNotNullOfOrNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@firstNotNullOfOrNull null
            if (
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    !isServedOrLocalWifi(network, caps)
            ) {
                network to caps
            } else null
        }
    }

    // default network events don't contain detailed capability information of underlying networks,
    // so we need to track separately
    private data class NetworkData(
        val defaultNetworkEvent: TransportEvent,
        val wifiNetworkEvent: TransportEvent,
        val cellularEvent: TransportEvent,
        val ethernetEvent: TransportEvent,
        val physicalDefault: PhysicalDefault?,
    )

    private data class PhysicalDefault(val network: Network, val isCellular: Boolean)

    /**
     * The network Android would make the default if no VPN were up. While our VPN is the default,
     * this is the only way to see that Android moved off a Wi-Fi it still validates, as it does for
     * a Wi-Fi it rates low quality. Null below Android 12 or when nothing matches.
     */
    private val physicalDefaultFlow: Flow<PhysicalDefault?> =
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || connectivityManager == null) {
            flowOf(null)
        } else {
            callbackFlow {
                val callback =
                    object : ConnectivityManager.NetworkCallback() {
                        override fun onCapabilitiesChanged(
                            network: Network,
                            caps: NetworkCapabilities,
                        ) {
                            trySend(
                                PhysicalDefault(
                                    network,
                                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
                                ),
                            )
                        }

                        override fun onLost(network: Network) {
                            trySend(null)
                        }
                    }
                val request =
                    NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                        .build()
                connectivityManager.registerBestMatchingNetworkCallback(
                    request,
                    callback,
                    Handler(Looper.getMainLooper()),
                )
                awaitClose {
                    runCatching { connectivityManager.unregisterNetworkCallback(callback) }
                        .onFailure { log.e(it) { "Error unregistering best network callback" } }
                }
            }
                .onStart { emit(null) }
                .distinctUntilChanged()
        }

    // combine our network flows to keep sync
    private val networkFlows: Flow<NetworkData> =
        combine(defaultNetworkFlow, wifiFlow, cellularFlow, ethernetFlow, physicalDefaultFlow) {
            defaultEvent,
            wifiEvent,
            cellularEvent,
            ethernetEvent,
            physicalDefault ->
            NetworkData(defaultEvent, wifiEvent, cellularEvent, ethernetEvent, physicalDefault)
        }

    private fun hasNotSuspended(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.P ||
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED)
    }

    private fun networkPresent(network: Network?): Boolean {
        if (network == null) return false
        return connectivityManager?.getNetworkCapabilities(network) != null
    }

    // For multi-sim selection, prefers foreground, then validated internet, then not suspended
    private fun pickBestCellularNetworkEntry(): Map.Entry<Network, NetworkCapabilities>? {
        val networksMap = activeCellularNetworks.value
        if (networksMap.isEmpty()) return null

        return networksMap.entries.maxByOrNull { (_, caps) ->
            // Network is an internal carrier MMS network
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)) {
                return@maxByOrNull -1000
            }

            var score = 0

            // OS prefers this network if Foreground
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND)) score += 100

            if (hasValidatedInternet(caps)) score += 50

            if (hasNotSuspended(caps)) score += 20

            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) score += 10

            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED)
            ) {
                score += 5
            }

            // Prefer higher bandwidth network as tiebreaker
            val bandwidthPoints = (caps.linkDownstreamBandwidthKbps / 100_000).coerceIn(0, 4)
            score += bandwidthPoints

            score
        }
    }

    @OptIn(FlowPreview::class)
    override val connectivityStateFlow: StateFlow<ConnectivityState?> =
        combine(
                networkFlows,
                airplaneModeState,
                configurationListener.detectionMethod,
                privateDnsFlow,
                configurationListener.wifiWithoutInternetAsMobile,
            ) {
                networkData,
                isAirplaneOn,
                detectionMethod,
                privateDnsSettings,
                wifiWithoutInternetAsMobile ->
                val defaultEvent = networkData.defaultNetworkEvent
                val permissions =
                    when (defaultEvent) {
                        is TransportEvent.Permissions -> defaultEvent.permissions
                        else ->
                            Permissions(
                                locationManager?.isLocationServicesEnabled() ?: false,
                                appContext.hasRequiredLocationPermissions(),
                            )
                    }

                // determine default network capabilities and network
                val (defaultCaps, defaultNetwork) =
                    when (defaultEvent) {
                        is TransportEvent.CapabilitiesChanged ->
                            defaultEvent.networkCapabilities to defaultEvent.network
                        else ->
                            connectivityManager?.activeNetwork?.let { network ->
                                connectivityManager.getNetworkCapabilities(network) to network
                            } ?: (null to null)
                    }

                // A missing default network is not itself an underlay loss. VPN startup and
                // airplane mode toggles null it out while Wi-Fi is still associated, and
                // publishing Disconnected there will flap auto tunnel. Real offline still
                // resolves to Disconnected below once no client transport remains.
                val defaultMissing = defaultCaps == null || defaultNetwork == null
                val isVpnActive =
                    defaultCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true

                val vpnState: VpnState =
                    if (!isVpnActive) {
                        VpnState.Inactive
                    } else {
                        VpnState.Active(
                            hasInternet =
                                defaultCaps.hasCapability(
                                    NetworkCapabilities.NET_CAPABILITY_VALIDATED,
                                ),
                        )
                    }

                fun routedOverMobile(network: Network, caps: NetworkCapabilities): Boolean =
                    wifiWithoutInternetAsMobile &&
                        isWifiBypassedForCellular(
                            network,
                            caps,
                            defaultNetwork,
                            defaultCaps,
                            networkData.physicalDefault,
                            isVpnActive,
                        )

                val physicalNetwork: ActiveNetwork =
                    when {
                        networkData.ethernetEvent is TransportEvent.CapabilitiesChanged &&
                            networkData.ethernetEvent.networkCapabilities.hasTransport(
                                NetworkCapabilities.TRANSPORT_ETHERNET,
                            ) &&
                            (!defaultMissing ||
                                networkPresent(networkData.ethernetEvent.network)) -> {
                            ActiveNetwork.Ethernet(
                                networkData.ethernetEvent.network,
                                networkData.ethernetEvent.networkCapabilities,
                            )
                        }

                        networkData.wifiNetworkEvent is TransportEvent.CapabilitiesChanged &&
                            networkData.wifiNetworkEvent.networkCapabilities.hasTransport(
                                NetworkCapabilities.TRANSPORT_WIFI,
                            ) &&
                            !isServedOrLocalWifi(
                                networkData.wifiNetworkEvent.network,
                                networkData.wifiNetworkEvent.networkCapabilities,
                            ) &&
                            (!defaultMissing ||
                                networkPresent(networkData.wifiNetworkEvent.network)) &&
                            !routedOverMobile(
                                networkData.wifiNetworkEvent.network,
                                networkData.wifiNetworkEvent.networkCapabilities,
                            ) -> {
                            val wifiEvent = networkData.wifiNetworkEvent
                            buildWifiNetwork(
                                network = wifiEvent.network,
                                caps = wifiEvent.networkCapabilities,
                                detectionMethod = detectionMethod,
                                lastActive = lastKnownActiveNetwork.value,
                            )
                        }

                        // Only use default as Wi‑Fi if it is not the VPN network
                        !isVpnActive &&
                            defaultCaps != null &&
                            defaultNetwork != null &&
                            defaultCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                            !isServedOrLocalWifi(defaultNetwork, defaultCaps) -> {
                            buildWifiNetwork(
                                network = defaultNetwork,
                                caps = defaultCaps,
                                detectionMethod = detectionMethod,
                                lastActive = lastKnownActiveNetwork.value,
                            )
                        }

                        !isVpnActive &&
                            defaultCaps != null &&
                            defaultNetwork != null &&
                            defaultCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) &&
                            !isServedOrLocalEthernet(defaultNetwork, defaultCaps) -> {
                            ActiveNetwork.Ethernet(defaultNetwork, defaultCaps)
                        }

                        else -> {
                            // certain OEMs fail to fire Wi-Fi callbacks while a VPN is active, to
                            // get around this, we
                            // use the all networks API to find the underlying Wi-Fi network and
                            // fallback to legacy detection for default mode
                            // as the capabilities won't have location restricted information
                            val oemFallbackWifiNetwork =
                                if (isVpnActive && needsUnderlyingWifiFallback) {
                                    findUnderlyingWifi()
                                        ?.takeUnless { (network, caps) ->
                                            routedOverMobile(network, caps)
                                        }
                                        ?.let { (network, caps) ->
                                            val method =
                                                if (detectionMethod == DEFAULT) {
                                                    LEGACY
                                                } else detectionMethod
                                            buildWifiNetwork(
                                                network,
                                                caps,
                                                method,
                                                lastKnownActiveNetwork.value,
                                            )
                                        }
                                } else null
                            if (oemFallbackWifiNetwork == null) {
                                val bestCellularEntry =
                                    if (isAirplaneOn) null
                                    else
                                        (pickBestCellularNetworkEntry()
                                                ?: activeCellularNetworks.value.entries
                                                    .firstOrNull())
                                            ?.takeUnless {
                                                defaultMissing && !networkPresent(it.key)
                                            }
                                if (bestCellularEntry != null) {
                                    ActiveNetwork.Cellular(
                                        bestCellularEntry.key,
                                        bestCellularEntry.value,
                                    )
                                } else {
                                    val cached = lastKnownActiveNetwork.value
                                    // Known SSID/BSSID stays cached across VPN start. Without
                                    // location permission that cache is never filled, so a live
                                    // client Wi-Fi still wins over Disconnected.
                                    if (
                                        cached !is ActiveNetwork.Disconnected &&
                                            (!defaultMissing || networkPresent(cached.network))
                                    ) {
                                        cached
                                    } else {
                                        findUnderlyingWifi()?.let { (network, caps) ->
                                            buildWifiNetwork(
                                                network,
                                                caps,
                                                detectionMethod,
                                                cached,
                                            )
                                        } ?: ActiveNetwork.Disconnected()
                                    }
                                }
                            } else oemFallbackWifiNetwork
                        }
                    }

                // Only store a Wi-Fi network if it has both a real SSID and BSSID
                // This prevents lastKnownActiveNetwork from being updated with
                // android default ssid bssid values, especially on VPN starts
                if (
                    physicalNetwork is ActiveNetwork.Wifi &&
                        physicalNetwork.ssid != ANDROID_UNKNOWN_SSID &&
                        physicalNetwork.bssid != ANDROID_UNKNOWN_BSSID
                ) {
                    lastKnownActiveNetwork.value = physicalNetwork
                } else if (physicalNetwork !is ActiveNetwork.Wifi) {
                    // Cellular, Ethernet, or Disconnected are always safe to store
                    lastKnownActiveNetwork.value = physicalNetwork
                }

                val underlyingNetwork: Network? =
                    when (physicalNetwork) {
                        is ActiveNetwork.Wifi -> physicalNetwork.network
                        is ActiveNetwork.Cellular -> physicalNetwork.network
                        is ActiveNetwork.Ethernet -> physicalNetwork.network
                        else -> null
                    }

                val effectiveDns =
                    DnsInfo(
                        servers = getDnsServers(defaultNetwork),
                        privateDnsMode = privateDnsSettings.mode,
                        privateDnsHostname = privateDnsSettings.hostname,
                    )
                val underlyingDns =
                    DnsInfo(
                        servers = getDnsServers(underlyingNetwork),
                        privateDnsMode = privateDnsSettings.mode,
                        privateDnsHostname = privateDnsSettings.hostname,
                    )

                ConnectivityState(
                    activeNetwork = physicalNetwork,
                    cellularNetworks = activeCellularNetworks.value,
                    locationPermissionsGranted = permissions.locationPermissionGranted,
                    locationServicesEnabled = permissions.locationServicesEnabled,
                    vpnState = vpnState,
                    airplaneModeOn = isAirplaneOn,
                    effectiveDnsInfo = effectiveDns,
                    underlyingDnsInfo = underlyingDns,
                    hasIpv6 = hasIpv6Support(underlyingNetwork, physicalNetwork),
                )
            }
            .distinctUntilChanged()
            .debounce(300.milliseconds)
            .stateIn(
                scope = applicationScope,
                started = SharingStarted.Eagerly,
                initialValue = null,
            )

    private suspend fun buildWifiNetwork(
        network: Network,
        caps: NetworkCapabilities,
        detectionMethod: WifiDetectionMethod,
        lastActive: ActiveNetwork?,
    ): ActiveNetwork.Wifi {
        val currentNetworkId = network.toString()

        // Generalized cache check for all detection mode
        // This prevents <unknown ssid> false positives during VPN starts
        if (
            lastActive is ActiveNetwork.Wifi &&
                lastActive.networkId == currentNetworkId &&
                lastActive.ssid != ANDROID_UNKNOWN_SSID &&
                lastActive.bssid != ANDROID_UNKNOWN_BSSID
        ) {
            log.d {
                "Reusing cached WiFi details (ssid=${lastActive.ssid}) " +
                    "for same networkId during VPN transition"
            }
            val linkPropsSnapshot =
                LinkPropertiesSnapshot.from(connectivityManager?.getLinkProperties(network))
            return ActiveNetwork.Wifi(
                ssid = lastActive.ssid,
                bssid = lastActive.bssid,
                securityType = lastActive.securityType,
                networkId = currentNetworkId,
                network = network,
                capabilities = caps,
                linkProperties = linkPropsSnapshot,
            )
        }

        // No good cached network, fetch fresh details
        val wifiDetails = getWifiDetailsByDetectionMethod(detectionMethod, caps, network)
        val fetchedSecurity =
            if (detectionMethod == DEFAULT && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                caps.getWifiSecurityType()
            } else {
                wifiManager?.getLegacySecurityType()
            }

        val linkPropsSnapshot =
            LinkPropertiesSnapshot.from(connectivityManager?.getLinkProperties(network))

        return ActiveNetwork.Wifi(
            ssid = wifiDetails.ssid,
            // normalize to uppercase
            bssid = wifiDetails.bssid.uppercase(),
            securityType = fetchedSecurity,
            networkId = currentNetworkId,
            network = network,
            capabilities = caps,
            linkProperties = linkPropsSnapshot,
        )
    }

    // rechecks location permissions onResume, recreating the Wi-Fi flows if they changed so we can
    // read an SSID we didn't have permission for before
    override fun checkPermissionsAndUpdateState() {
        val isGranted = appContext.hasRequiredLocationPermissions()
        if (
            connectivityStateFlow.replayCache.firstOrNull()?.locationPermissionsGranted != isGranted
        ) {
            log.d { "Location permissions changed, restarting flows" }
            permissionsChangedFlow.update { !permissionsChangedFlow.value }
        }
    }
}
