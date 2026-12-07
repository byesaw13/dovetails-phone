package services.dovetails.phone

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build

/** Latest GPS fix. The location service writes it; this watcher only reads it. */
object LastFix {
    @Volatile var current: Logic.Fix? = null
}

/**
 * Truck radio link up and down. Only the RAM and the GMC are queued.
 * A missing fix is still queued; coordinates are omitted. No location_update.
 */
class BluetoothWatcher : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!canRead(context)) return
        when (intent.action) {
            BluetoothAdapter.ACTION_STATE_CHANGED -> onRadioOff(context, intent)
            BluetoothDevice.ACTION_ACL_CONNECTED -> onLink(context, intent, true)
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> onLink(context, intent, false)
        }
    }

    /** The radio switch does not send a per-device disconnect. Leave the remembered truck. */
    private fun onRadioOff(context: Context, intent: Intent) {
        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
        if (state != BluetoothAdapter.STATE_OFF) return
        val prefs = Prefs(context)
        val mac = Logic.truckToLeaveWhenRadioOff(prefs.linkedTruckMac) ?: return
        prefs.linkedTruckMac = null
        queue(context, "vehicle_disconnect", mac)
    }

    private fun onLink(context: Context, intent: Intent, connected: Boolean) {
        val mac = address(intent) ?: return
        val kind = Logic.vehicleEventKind(mac, connected) ?: return
        val prefs = Prefs(context)
        if (connected) {
            prefs.linkedTruckMac = mac
        } else if (prefs.linkedTruckMac.equals(mac, ignoreCase = true)) {
            prefs.linkedTruckMac = null
        }
        queue(context, kind, mac)
    }

    private fun queue(context: Context, kind: String, mac: String) {
        val prefs = Prefs(context)
        val queued = Logic.queuedLocation(prefs.deviceId, kind, System.currentTimeMillis(), mac, LastFix.current)
        Store.get(context).addEvent(queued.id, "location", queued.payload)
        PhoneService.start(context)
    }

    /** Null when the device is missing, or reading the address is not allowed. */
    @SuppressLint("MissingPermission")
    private fun address(intent: Intent): String? {
        val device = device(intent) ?: return null
        return try {
            device.address?.takeIf { it.isNotBlank() }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun device(intent: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    companion object {
        /** Null when Android 12+ has not granted BLUETOOTH_CONNECT. Does not throw. */
        fun register(context: Context): BluetoothWatcher? {
            if (!canRead(context)) return null
            val watcher = BluetoothWatcher()
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    // ACL link broadcasts are sent by the system.
                    context.registerReceiver(watcher, filter, Context.RECEIVER_EXPORTED)
                } else {
                    context.registerReceiver(watcher, filter)
                }
            } catch (_: SecurityException) {
                return null
            }
            return watcher
        }

        fun unregister(context: Context, watcher: BluetoothWatcher?) {
            if (watcher == null) return
            try {
                context.unregisterReceiver(watcher)
            } catch (_: IllegalArgumentException) {
                // Already unregistered.
            }
        }

        private fun canRead(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
            return context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        }
    }
}
