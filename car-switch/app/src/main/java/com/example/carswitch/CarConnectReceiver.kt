package com.example.carswitch

import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Runs when a Bluetooth device connects. If it is one of your saved cars, that car
 * becomes the active car and you get a notification with its Android Auto checklist.
 */
class CarConnectReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val device = BluetoothSupport.deviceFromIntent(intent) ?: return

        val store = CarStore(context)
        val car = store.loadCars().firstOrNull {
            it.btAddress.equals(device.address, ignoreCase = true)
        } ?: return

        store.activeCarId = car.id
        Notifications.showConnected(context, car)
    }
}
