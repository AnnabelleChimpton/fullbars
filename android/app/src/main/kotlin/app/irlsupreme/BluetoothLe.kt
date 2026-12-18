package app.irlsupreme

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattConnectionSettings
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresPermission

/** Both callers request their own MTU after connection and dispatch work from the Bluetooth callback. */
@RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
internal fun BluetoothDevice.connectLe(context: Context, callback: BluetoothGattCallback): BluetoothGatt? {
    if (Build.VERSION.SDK_INT >= 37) {
        val settings = BluetoothGattConnectionSettings.Builder()
            .setTransport(BluetoothDevice.TRANSPORT_LE)
            .setAutoConnectEnabled(false)
            .setAutomaticMtuEnabled(false)
            .build()
        return connectGatt(settings, { task -> task.run() }, callback)
    }
    @Suppress("DEPRECATION")
    return connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
}
