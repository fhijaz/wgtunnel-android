package com.zaneschepke.wireguardautotunnel.ui.screens.autotunnel

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bluetooth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.service.autotunnel.BluetoothCar
import com.zaneschepke.wireguardautotunnel.ui.common.button.SurfaceRow
import com.zaneschepke.wireguardautotunnel.ui.common.text.DescriptionText
import com.zaneschepke.wireguardautotunnel.util.extensions.launchAppSettings

/**
 * Pick the one paired device that is the car. Android Auto projection stops tunnels without any of
 * this; the car is what stops a tunnel that is already up before the car can project.
 *
 * The permission prompt has an explicit button, not just a tappable row, and denial is never a dead
 * end. Android stops showing the prompt entirely after a denial or two and answers the request
 * itself, so the dialog offers both another try and app settings, and the row re-reads permission
 * and selection on resume so a grant made in settings shows up without restarting the app.
 */
@Composable
fun BluetoothCarRow() {
    val context = LocalContext.current
    var selection by remember { mutableStateOf(BluetoothCar.selection(context)) }
    var permission by remember { mutableStateOf(BluetoothCar.hasPermission(context)) }
    var showPicker by remember { mutableStateOf(false) }
    var showPermissionNote by remember { mutableStateOf(false) }

    // A grant made in app settings, or a car picked in another visit, must show on return
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        permission = BluetoothCar.hasPermission(context)
        selection = BluetoothCar.selection(context)
    }

    val permissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            permission = granted
            if (granted) showPicker = true else showPermissionNote = true
        }

    fun requestPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            showPermissionNote = true
        }
    }

    fun open() {
        permission = BluetoothCar.hasPermission(context)
        if (permission) showPicker = true else requestPermission()
    }

    SurfaceRow(
        leading = { Icon(Icons.Outlined.Bluetooth, contentDescription = null) },
        title = stringResource(R.string.bluetooth_car),
        description = {
            Column {
                DescriptionText(
                    buildAnnotatedString {
                        withStyle(style = SpanStyle(fontWeight = FontWeight.Bold)) {
                            append(selection?.name ?: stringResource(R.string.bluetooth_car_none))
                        }
                    },
                )
                DescriptionText(
                    stringResource(
                        when {
                            selection == null -> R.string.bluetooth_car_status_none
                            !permission ->
                                R.string.bluetooth_car_status_permission
                            BluetoothCar.adapter(context)?.let {
                                runCatching { it.isEnabled }.getOrDefault(false)
                            } == true -> R.string.bluetooth_car_status_on
                            else -> R.string.bluetooth_car_status_off
                        },
                    ),
                )
                DescriptionText(stringResource(R.string.bluetooth_car_desc))
                if (selection == null || !permission) {
                    Button(onClick = { open() }) {
                        Text(
                            stringResource(
                                if (permission) R.string.bluetooth_car_pick
                                else R.string.bluetooth_car_allow
                            )
                        )
                    }
                }
            }
        },
        onClick = { open() },
    )

    if (showPermissionNote) {
        AlertDialog(
            onDismissRequest = { showPermissionNote = false },
            title = { Text(stringResource(R.string.bluetooth_car)) },
            text = {
                Column {
                    Text(stringResource(R.string.bluetooth_car_permission))
                    // Android may never show the prompt again after a denial, so settings is
                    // always offered rather than guessed from the rationale flag
                    TextButton(
                        onClick = {
                            showPermissionNote = false
                            context.launchAppSettings()
                        }
                    ) {
                        Text(stringResource(R.string.open_settings))
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showPermissionNote = false
                        requestPermission()
                    }
                ) {
                    Text(stringResource(R.string.bluetooth_car_try_again))
                }
            },
            dismissButton = {
                TextButton(onClick = { showPermissionNote = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }

    if (showPicker) {
        // Re-read on every open, so the list is populated right after a grant
        val devices = remember(showPicker, permission) { BluetoothCar.pairedDevices(context) }
        AlertDialog(
            onDismissRequest = { showPicker = false },
            title = { Text(stringResource(R.string.bluetooth_car_pick)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    if (devices.isEmpty()) {
                        Text(stringResource(R.string.bluetooth_car_no_devices))
                    }
                    devices.forEach { device ->
                        Text(
                            text = device.name,
                            style =
                                MaterialTheme.typography.bodyLarge.copy(
                                    fontWeight =
                                        if (device.address == selection?.address) FontWeight.Bold
                                        else FontWeight.Normal,
                                ),
                            modifier =
                                Modifier.fillMaxWidth()
                                    .clickable {
                                        BluetoothCar.select(context, device)
                                        selection = device
                                        showPicker = false
                                    }
                                    .padding(vertical = 12.dp),
                        )
                    }
                }
            },
            confirmButton = {
                if (selection != null) {
                    TextButton(
                        onClick = {
                            BluetoothCar.select(context, null)
                            selection = null
                            showPicker = false
                        },
                    ) {
                        Text(stringResource(R.string.bluetooth_car_clear))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showPicker = false }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
