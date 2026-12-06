package com.example.carswitch

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat

data class BtDevice(val name: String, val address: String)

/**
 * Bluetooth helpers. Android does not let apps pair, unpair or connect Bluetooth
 * devices on their own, so this only reads the state and opens the settings screens.
 */
object BluetoothSupport {

    /** Package name of Android Auto. */
    const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"

    fun hasConnectPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private fun adapter(context: Context): BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    /** Paired devices, sorted by name. Empty if permission is missing or Bluetooth is unavailable. */
    @SuppressLint("MissingPermission")
    fun bondedDevices(context: Context): List<BtDevice> {
        if (!hasConnectPermission(context)) return emptyList()
        val bonded = adapter(context)?.bondedDevices ?: return emptyList()
        return bonded
            .map { BtDevice(name = it.name ?: it.address, address = it.address) }
            .sortedBy { it.name.lowercase() }
    }

    /**
     * Addresses of devices currently connected over the audio (A2DP) or hands-free (HFP)
     * profiles. Calls [onResult] on the main thread, with an empty set if nothing can be read.
     */
    @SuppressLint("MissingPermission")
    fun connectedAddresses(context: Context, onResult: (Set<String>) -> Unit) {
        val adapter = adapter(context)
        if (adapter == null || !adapter.isEnabled || !hasConnectPermission(context)) {
            onResult(emptySet())
            return
        }
        val found = mutableSetOf<String>()
        val profiles = intArrayOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET)
        var pending = profiles.size

        fun finishOne() {
            pending--
            if (pending == 0) onResult(found)
        }

        for (profile in profiles) {
            val started = adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profileId: Int, proxy: BluetoothProfile) {
                    found.addAll(proxy.connectedDevices.map { it.address })
                    adapter.closeProfileProxy(profileId, proxy)
                    finishOne()
                }

                override fun onServiceDisconnected(profileId: Int) = Unit
            }, profile)
            if (!started) finishOne()
        }
    }

    fun bluetoothSettingsIntent(): Intent = Intent(Settings.ACTION_BLUETOOTH_SETTINGS)

    /** App info page for Android Auto, where you can reach its settings and permissions. */
    fun androidAutoSettingsIntent(): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.parse("package:$ANDROID_AUTO_PACKAGE"))

    /** Extracts the device from an ACL broadcast, on every Android version. */
    @Suppress("DEPRECATION")
    fun deviceFromIntent(intent: Intent): android.bluetooth.BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(
                android.bluetooth.BluetoothDevice.EXTRA_DEVICE,
                android.bluetooth.BluetoothDevice::class.java,
            )
        } else {
            intent.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
        }
}
