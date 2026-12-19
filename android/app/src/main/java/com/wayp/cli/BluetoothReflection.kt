package com.wayp.cli

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import java.io.IOException

/**
 * mesh.c (and any other wayp node) binds/connects to a fixed RFCOMM
 * channel directly, without registering an SDP service record.
 * Android's public API only exposes RFCOMM via SDP lookup
 * (createRfcommSocketToServiceRecord / listenUsingRfcommWithServiceRecord),
 * so we use the documented-but-hidden fixed-channel methods instead,
 * via reflection. This is the standard technique other Android
 * Bluetooth-serial libraries use for the exact same reason.
 */

@Throws(IOException::class)
fun openFixedChannelSocket(device: BluetoothDevice, channel: Int): BluetoothSocket {
    try {
        val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
        return method.invoke(device, channel) as BluetoothSocket
    } catch (e: Exception) {
        throw IOException("Could not open RFCOMM channel $channel via reflection", e)
    }
}

@Throws(IOException::class)
fun openFixedChannelListener(adapter: BluetoothAdapter, channel: Int): BluetoothServerSocket {
    try {
        val method = adapter.javaClass.getMethod("listenUsingRfcommOn", Int::class.javaPrimitiveType)
        return method.invoke(adapter, channel) as BluetoothServerSocket
    } catch (e: Exception) {
        throw IOException("Could not listen on RFCOMM channel $channel via reflection", e)
    }
}
