package com.mybuds.automation

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mybuds.hub
import com.mybuds.quick.BudsWidget

/** Starts the automation when the chosen buds connect to the phone, and corrects the widget when they go. */
class BudsConnectedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == BluetoothDevice.ACTION_ACL_DISCONNECTED) {
            // The app may have been closed since the widget last heard from the buds.
            BudsWidget.show(context)
            return
        }
        // The sound can connect long after the rest, for example when the buds are picked in Bluetooth settings.
        val sound = intent.action == BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED &&
            intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1) == BluetoothProfile.STATE_CONNECTED
        if (!sound && intent.action != BluetoothDevice.ACTION_ACL_CONNECTED) return
        val hub = context.hub
        if (!AutomationService.hasPermission(context) || (!sound && AutomationService.gaveUpRecently(hub))) return
        val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
        if (device.address != hub.savedAddress || !hub.rule.value.anyOn) return
        try {
            AutomationService.start(context, budsJustConnected = true)
        } catch (e: IllegalStateException) {
            hub.log("Automation could not start in the background: ${e.message}")
        }
    }
}
