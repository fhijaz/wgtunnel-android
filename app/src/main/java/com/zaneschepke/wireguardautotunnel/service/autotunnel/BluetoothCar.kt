package com.zaneschepke.wireguardautotunnel.service.autotunnel

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import co.touchlab.kermit.Logger
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

private val log = Logger.withTag("BluetoothCar")

/** The one paired device the user picked as their car. Never logged. */
data class BluetoothCarSelection(val address: String, val name: String) {
    override fun toString(): String = "BluetoothCarSelection(redacted)"
}

/**
 * Wireless Android Auto always starts with a Bluetooth connection to the car, before the Wi-Fi
 * handoff a VPN can break. The car network itself may be app-specific and invisible to this app,
 * so the selected car connecting over Bluetooth is the reliable signal to stop tunnels first.
 *
 * Selection lives in its own preferences file, not the settings database, so no schema migration
 * is needed and clearing it restores the exact previous behavior.
 */
object BluetoothCar {
    private const val PREFS_NAME = "bluetooth_car"
    private const val PROFILE_POLL_MS = 10_000L
    private const val KEY_ADDRESS = "address"
    private const val KEY_NAME = "name"

    const val BUILD_MARKER = "aa5"

    /** Redacted yes/no state for the periodic service log. No identifiers, ever. */
    data class Diagnostic(
        val carSelected: Boolean = false,
        val btPermission: Boolean = false,
        val bluetoothOn: Boolean = false,
        val btConnected: Boolean = false,
    )

    @Volatile var diagnostic: Diagnostic = Diagnostic()
        private set

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun selection(context: Context): BluetoothCarSelection? {
        val prefs = prefs(context)
        val address = prefs.getString(KEY_ADDRESS, null)?.takeIf { it.isNotBlank() } ?: return null
        return BluetoothCarSelection(address, prefs.getString(KEY_NAME, null).orEmpty())
    }

    fun select(context: Context, selection: BluetoothCarSelection?) {
        prefs(context).edit().apply {
            if (selection == null) {
                remove(KEY_ADDRESS)
                remove(KEY_NAME)
            } else {
                putString(KEY_ADDRESS, selection.address)
                putString(KEY_NAME, selection.name)
            }
            apply()
        }
        log.i { "AADIAG bluetooth car selected=${selection != null}" }
    }

    fun selectionFlow(context: Context): Flow<BluetoothCarSelection?> = callbackFlow {
        val prefs = prefs(context)
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
                trySend(selection(context))
            }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(selection(context))
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
        .distinctUntilChanged()

    fun hasPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED

    fun adapter(context: Context): BluetoothAdapter? =
        (context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE)
                as? BluetoothManager)
            ?.adapter

    /** Paired devices for the picker, name first. Empty without permission or Bluetooth. */
    @SuppressLint("MissingPermission")
    fun pairedDevices(context: Context): List<BluetoothCarSelection> {
        if (!hasPermission(context)) return emptyList()
        val adapter = adapter(context) ?: return emptyList()
        return runCatching {
                adapter.bondedDevices.orEmpty().map {
                    BluetoothCarSelection(it.address, it.name?.takeIf { n -> n.isNotBlank() } ?: "Bluetooth device")
                }
            }
            .getOrDefault(emptyList())
            .sortedBy { it.name.lowercase() }
    }

    /**
     * Whether the selected device, and only that device, is connected. ACL connected and
     * disconnected are on Android's implicit broadcast exception list, and the receiver is
     * registered dynamically by the auto tunnel foreground service besides, so this works from
     * the background. Initial state comes from the headset and A2DP profile proxies, the profiles
     * a car holds, since an ordinary app cannot ask a device directly whether it is connected.
     */
    @SuppressLint("MissingPermission")
    fun connectedFlow(context: Context, selection: BluetoothCarSelection?): Flow<Boolean> =
        callbackFlow {
            val appContext = context.applicationContext
            val adapter = adapter(appContext)
            val permission = hasPermission(appContext)
            val enabled = selection != null && permission && adapter != null

            fun bluetoothOn() =
                adapter != null && runCatching { adapter.isEnabled }.getOrDefault(false)

            // ACL and profile are tracked separately, so a profile poll that sees nothing
            // can never override a live ACL connection, and vice versa. Guarded by one lock:
            // the receiver, profile callbacks and the poll run on different threads.
            val lock = Any()
            var state = CarConnectionState()
            var lastSent: Boolean? = null

            fun publish(why: String) {
                val connected = enabled && state.connected
                diagnostic =
                    Diagnostic(selection != null, permission, bluetoothOn(), connected)
                if (connected != lastSent) {
                    lastSent = connected
                    log.i { "AADIAG bluetooth selected device connected=$connected via=$why" }
                }
                trySend(connected)
            }

            fun change(why: String, block: (CarConnectionState) -> CarConnectionState) {
                synchronized(lock) {
                    state = block(state)
                    publish(why)
                }
            }

            // Held for the life of the subscription so profiles can be polled, not just
            // asked once. A proxy can connect late, or only after Bluetooth turns on.
            val proxies = mutableMapOf<Int, BluetoothProfile>()
            val requested = mutableSetOf<Int>()

            fun pollProfiles() {
                if (!enabled || selection == null) return
                val held = synchronized(lock) { proxies.values.toList() }
                if (held.isEmpty()) return // Unknown yet, not "disconnected"
                val profileConnected =
                    held.any { proxy ->
                        runCatching {
                                proxy.connectedDevices.any { it.address == selection.address }
                            }
                            .getOrDefault(false)
                    }
                change("profilePoll") { it.withProfile(profileConnected) }
            }

            val profileListener =
                object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        synchronized(lock) { proxies[profile] = proxy }
                        pollProfiles()
                    }

                    override fun onServiceDisconnected(profile: Int) {
                        synchronized(lock) {
                            proxies.remove(profile)
                            requested.remove(profile)
                        }
                    }
                }

            fun requestProxies() {
                if (!enabled || adapter == null || !bluetoothOn()) return
                listOf(BluetoothProfile.HEADSET, BluetoothProfile.A2DP).forEach { profile ->
                    val needed =
                        synchronized(lock) {
                            if (profile in proxies || profile in requested) false
                            else {
                                requested += profile
                                true
                            }
                        }
                    if (needed) {
                        val ok =
                            runCatching {
                                    adapter.getProfileProxy(appContext, profileListener, profile)
                                }
                                .getOrDefault(false)
                        if (!ok) synchronized(lock) { requested.remove(profile) }
                    }
                }
            }

            // Registered even with no selection or permission: any ACL event in the log
            // separates "no Bluetooth event arrived" from "wrong device selected".
            // ACL actions are protected system broadcasts, hence RECEIVER_EXPORTED.
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        when (intent.action) {
                            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                                val on =
                                    intent.getIntExtra(
                                        BluetoothAdapter.EXTRA_STATE,
                                        BluetoothAdapter.ERROR,
                                    ) == BluetoothAdapter.STATE_ON
                                if (on) {
                                    requestProxies()
                                    synchronized(lock) { publish("bluetoothOn") }
                                } else {
                                    synchronized(lock) {
                                        proxies.clear()
                                        requested.clear()
                                    }
                                    change("bluetoothOff") { CarConnectionState() }
                                }
                            }
                            BluetoothDevice.ACTION_ACL_CONNECTED,
                            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                                val isConnected =
                                    intent.action == BluetoothDevice.ACTION_ACL_CONNECTED
                                // Address is compared, never logged. Without permission it
                                // may be unreadable, which simply reads as not selected.
                                val address =
                                    intent.bluetoothDevice()?.let {
                                        runCatching { it.address }.getOrNull()
                                    }
                                val selectedDevice =
                                    selection != null && address == selection.address
                                log.i {
                                    "AADIAG bluetooth acl connected=${if (isConnected) "yes" else "no"} " +
                                        "selectedDevice=${if (selectedDevice) "yes" else "no"}"
                                }
                                if (selectedDevice) change("acl") { it.withAcl(isConnected) }
                            }
                        }
                    }
                }
            val filter =
                IntentFilter().apply {
                    addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                    addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                    addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                }
            val registered =
                runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                        } else {
                            @Suppress("UnspecifiedRegisterReceiverFlag")
                            appContext.registerReceiver(receiver, filter)
                        }
                    }
                    .isSuccess
            if (!registered) log.i { "AADIAG bluetooth receiver registration failed" }

            synchronized(lock) { publish("initial") }
            log.i {
                "AADIAG bluetooth build=$BUILD_MARKER selected=${selection != null} " +
                    "permission=$permission bluetoothOn=${bluetoothOn()}"
            }
            requestProxies()

            // Catches already-connected at service start and any missed ACL transition.
            // runCatching per tick so diagnostics can never take the service down.
            val poller = launch {
                while (isActive) {
                    delay(PROFILE_POLL_MS)
                    runCatching {
                        requestProxies()
                        pollProfiles()
                        // Keep the periodic log's bluetoothOn fresh even with no proxies
                        synchronized(lock) { publish("poll") }
                    }
                }
            }

            awaitClose {
                poller.cancel()
                if (registered) runCatching { appContext.unregisterReceiver(receiver) }
                val held = synchronized(lock) { proxies.toMap().also { proxies.clear() } }
                held.forEach { (profile, proxy) ->
                    runCatching { adapter?.closeProfileProxy(profile, proxy) }
                }
            }
        }
            .distinctUntilChanged()

    private fun Intent.bluetoothDevice(): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION") getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
}

/**
 * ACL and profile connection tracked apart. Connected is either one, so a profile poll that
 * sees nothing never overrides a live ACL connection, and a missed ACL broadcast is still
 * caught by the next profile poll.
 */
data class CarConnectionState(val acl: Boolean = false, val profile: Boolean = false) {
    val connected: Boolean
        get() = acl || profile

    fun withAcl(value: Boolean) = copy(acl = value)

    fun withProfile(value: Boolean) = copy(profile = value)
}
