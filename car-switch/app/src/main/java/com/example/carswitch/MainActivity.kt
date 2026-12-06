package com.example.carswitch

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.item
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                CarSwitchScreen()
            }
        }
    }
}

private fun requiredPermissions(): Array<String> = buildList {
    if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
}.toTypedArray()

private fun Context.startSettings(intent: Intent): Boolean =
    try {
        startActivity(intent)
        true
    } catch (e: ActivityNotFoundException) {
        false
    }

@Composable
private fun CarSwitchScreen() {
    val context = LocalContext.current
    val store = remember { CarStore(context) }

    var cars by remember { mutableStateOf(store.loadCars()) }
    var activeId by remember { mutableStateOf(store.activeCarId) }
    var connected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var hasBluetooth by remember { mutableStateOf(BluetoothSupport.hasConnectPermission(context)) }
    var editorCar by remember { mutableStateOf<Car?>(null) }
    var showEditor by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        cars = store.loadCars()
        activeId = store.activeCarId
        hasBluetooth = BluetoothSupport.hasConnectPermission(context)
        BluetoothSupport.connectedAddresses(context) { connected = it }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { refresh() }

    LaunchedEffect(Unit) {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permissionLauncher.launch(missing.toTypedArray())
    }

    // Re-read state every time the screen comes back, e.g. after visiting Bluetooth settings.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = {
                    editorCar = null
                    showEditor = true
                },
                icon = { Text("+") },
                text = { Text("Add car") },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text("Car Switch", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "Keep a profile for each car. Android Auto's own settings can't be changed by apps, " +
                        "so each profile holds a checklist of what to set.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            if (!hasBluetooth) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Bluetooth permission is needed to read your paired cars.")
                            Button(onClick = { permissionLauncher.launch(requiredPermissions()) }) {
                                Text("Grant permission")
                            }
                        }
                    }
                }
            }

            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        if (!context.startSettings(BluetoothSupport.bluetoothSettingsIntent())) {
                            status = "Couldn't open Bluetooth settings on this phone."
                        }
                    }) { Text("Bluetooth settings") }
                    OutlinedButton(onClick = {
                        if (!context.startSettings(BluetoothSupport.androidAutoSettingsIntent())) {
                            status = "Couldn't open Android Auto. Is it installed?"
                        }
                    }) { Text("Android Auto") }
                }
            }

            status?.let { message ->
                item { Text(message, style = MaterialTheme.typography.bodyMedium) }
            }

            if (cars.isEmpty()) {
                item {
                    Text(
                        "No cars yet. Tap Add car, pick the car's paired Bluetooth device, " +
                            "and list the Android Auto settings you want for it.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            items(cars, key = { it.id }) { car ->
                CarCard(
                    car = car,
                    isActive = car.id == activeId,
                    isConnected = connected.any { it.equals(car.btAddress, ignoreCase = true) },
                    onMakeActive = {
                        store.activeCarId = car.id
                        activeId = car.id
                        status = "${car.name} is now the active car. Connect it in Bluetooth settings, " +
                            "then check its checklist."
                    },
                    onEdit = {
                        editorCar = car
                        showEditor = true
                    },
                )
            }
        }
    }

    if (showEditor) {
        CarEditorDialog(
            initial = editorCar,
            store = store,
            onDismiss = { showEditor = false },
            onSaved = {
                showEditor = false
                refresh()
            },
        )
    }
}

@Composable
private fun CarCard(
    car: Car,
    isActive: Boolean,
    isConnected: Boolean,
    onMakeActive: () -> Unit,
    onEdit: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    car.name,
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                if (isConnected) {
                    Text("● Connected", style = MaterialTheme.typography.labelLarge)
                }
            }

            Text(
                "Bluetooth: ${car.btName.ifBlank { car.btAddress }}",
                style = MaterialTheme.typography.bodySmall,
            )

            if (car.checklist.isNotEmpty()) {
                Text(
                    car.checklist.joinToString("\n") { "• $it" },
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            if (car.notes.isNotBlank()) {
                Text(car.notes, style = MaterialTheme.typography.bodySmall)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isActive) {
                    Text("Active car", style = MaterialTheme.typography.labelLarge)
                } else {
                    Button(onClick = onMakeActive) { Text("Make active") }
                }
                OutlinedButton(onClick = onEdit) { Text("Edit") }
            }
        }
    }
}

@Composable
private fun CarEditorDialog(
    initial: Car?,
    store: CarStore,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val context = LocalContext.current
    val devices = remember { BluetoothSupport.bondedDevices(context) }

    var name by remember { mutableStateOf(initial?.name ?: "") }
    var selected by remember {
        mutableStateOf(initial?.let { BtDevice(it.btName.ifBlank { it.btAddress }, it.btAddress) })
    }
    var checklistText by remember { mutableStateOf(initial?.checklist?.joinToString("\n") ?: "") }
    var notes by remember { mutableStateOf(initial?.notes ?: "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Add car" else "Edit car") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Car name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Text("Bluetooth device", style = MaterialTheme.typography.titleSmall)
                if (devices.isEmpty()) {
                    Text(
                        "No paired devices found. Pair the car in Bluetooth settings first, " +
                            "and allow Bluetooth permission.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                devices.forEach { device ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selected = device },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = selected?.address == device.address,
                            onClick = { selected = device },
                        )
                        Text(device.name)
                    }
                }

                OutlinedTextField(
                    value = checklistText,
                    onValueChange = { checklistText = it },
                    label = { Text("Android Auto settings for this car (one per line)") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("Notes") },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            val device = selected
            TextButton(
                enabled = name.isNotBlank() && device != null,
                onClick = {
                    if (device != null) {
                        store.upsert(
                            Car(
                                id = initial?.id ?: store.newId(),
                                name = name.trim(),
                                btAddress = device.address,
                                btName = device.name,
                                checklist = checklistText.lines()
                                    .map { it.trim() }
                                    .filter { it.isNotEmpty() },
                                notes = notes.trim(),
                            ),
                        )
                        onSaved()
                    }
                },
            ) { Text("Save") }
        },
        dismissButton = {
            Row {
                if (initial != null) {
                    TextButton(onClick = {
                        store.delete(initial.id)
                        onSaved()
                    }) { Text("Delete") }
                }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}
