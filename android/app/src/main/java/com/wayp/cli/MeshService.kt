package com.wayp.cli

import android.app.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Keeps the Bluetooth mesh alive while the app is backgrounded or the
 * screen is off, by running as a foreground service with its own
 * notification. Holds every active peer connection, listens for new
 * incoming ones, periodically scans for nearby devices, and floods
 * chat messages exactly like mesh.c does on the desktop side.
 */
class MeshService : Service() {

    companion object {
        const val CHANNEL_ID = "wayp_mesh"
        const val NOTIFICATION_ID = 1
        const val ACTION_MESSAGE = "com.wayp.cli.MESSAGE"
        const val ACTION_PEER_COUNT = "com.wayp.cli.PEER_COUNT"
        const val EXTRA_NICKNAME = "nickname"
        const val EXTRA_SENDER = "sender"
        const val EXTRA_TEXT = "text"
        const val EXTRA_PEER_COUNT = "count"
        const val EXTRA_SYSTEM = "system"

        /**
         * Survives Activity recreation (some OEM skins recreate the Activity
         * when an external permission screen opens on top). Without this,
         * MainActivity could call startForegroundService() a second time for
         * an already-running service; each call expects its own matching
         * startForeground(), but the singleton service only makes that call
         * once, so the second one times out and crashes the app.
         */
        @Volatile
        var isActive = false
    }

    inner class LocalBinder : Binder() {
        fun getService(): MeshService = this@MeshService
    }

    private val binder = LocalBinder()
    private val executor = Executors.newCachedThreadPool()
    private val peers = ConcurrentHashMap<String, PeerConnection>() // key: device address
    private val seenCache = SeenCache()
    private var nickname: String = "anon"
    private var serverSocket: BluetoothServerSocket? = null
    private var running = false

    private val discoveryHandler = Handler(Looper.getMainLooper())
    private val discoveryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != BluetoothDevice.ACTION_FOUND) return
            @Suppress("DEPRECATION")
            val device: BluetoothDevice? = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            if (device != null) connectToDeviceIfNew(device)
        }
    }

    private inner class PeerConnection(val address: String, val socket: BluetoothSocket) {
        val input = DataInputStream(socket.inputStream)
        val output = DataOutputStream(socket.outputStream)

        fun send(packet: String) {
            try {
                sendMessage(output, packet)
            } catch (_: IOException) {
                disconnect(address)
            }
        }

        fun close() {
            try { socket.close() } catch (_: IOException) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    @Suppress("MissingPermission") // caller (MainActivity) must have checked permissions first
    fun start(nickname: String) {
        if (running) return
        running = true
        isActive = true
        this.nickname = nickname

        startForeground(NOTIFICATION_ID, buildNotification(0))
        registerReceiver(discoveryReceiver, IntentFilter(BluetoothDevice.ACTION_FOUND))

        executor.execute { listenLoop() }
        scheduleDiscoveryCycle()
    }

    fun stop() {
        running = false
        isActive = false
        discoveryHandler.removeCallbacksAndMessages(null)
        try { unregisterReceiver(discoveryReceiver) } catch (_: Exception) {}
        BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery()
        serverSocket?.close()
        peers.values.forEach { it.close() }
        peers.clear()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    fun peerCount(): Int = peers.size

    fun sendLocalMessage(text: String) {
        val id = generateMessageId()
        seenCache.markAndCheckSeen(id) // don't re-process our own flood if it loops back
        val packet = buildPacket(id, MESH_DEFAULT_TTL, nickname, text)
        floodToPeers(packet, exclude = null)
    }

    private fun floodToPeers(packet: String, exclude: String?) {
        for ((address, peer) in peers) {
            if (address != exclude) peer.send(packet)
        }
    }

    @Suppress("MissingPermission")
    private fun listenLoop() {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return

        while (running) {
            try {
                val socket = openFixedChannelListener(adapter, MESH_RFCOMM_CHANNEL)
                serverSocket = socket
                while (running) {
                    val accepted = socket.accept() ?: break
                    val address = accepted.remoteDevice.address
                    if (peers.containsKey(address)) {
                        accepted.close() // already connected the other way
                    } else {
                        registerPeer(address, accepted)
                    }
                }
            } catch (e: IOException) {
                if (running) Thread.sleep(2000) // retry listening after a brief pause
            }
        }
    }

    @Suppress("MissingPermission")
    private fun connectToDeviceIfNew(device: BluetoothDevice) {
        val address = device.address
        if (peers.containsKey(address)) return

        executor.execute {
            try {
                val socket = openFixedChannelSocket(device, MESH_RFCOMM_CHANNEL)
                socket.connect()
                if (peers.containsKey(address)) {
                    socket.close()
                } else {
                    registerPeer(address, socket)
                }
            } catch (_: IOException) {
                // not a wayp node, or out of range by the time we tried: ignore
            }
        }
    }

    private fun registerPeer(address: String, socket: BluetoothSocket) {
        val peer = PeerConnection(address, socket)
        peers[address] = peer
        broadcastPeerCount()
        broadcastSystemMessage("Peer connected ($address). ${peers.size} peer(s) now.")

        executor.execute {
            try {
                while (running) {
                    val packet = recvMessage(peer.input) ?: break
                    val message = parsePacket(packet) ?: continue
                    if (seenCache.markAndCheckSeen(message.id)) continue

                    broadcastChatMessage(message.nickname, message.text)

                    if (message.ttl > 1) {
                        val forwarded = buildPacket(message.id, message.ttl - 1, message.nickname, message.text)
                        floodToPeers(forwarded, exclude = address)
                    }
                }
            } catch (_: IOException) {
            } finally {
                disconnect(address)
            }
        }
    }

    private fun disconnect(address: String) {
        peers.remove(address)?.close()
        broadcastPeerCount()
        broadcastSystemMessage("A peer disconnected. ${peers.size} peer(s) left.")
    }

    @Suppress("MissingPermission")
    private fun scheduleDiscoveryCycle() {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        val cycle = object : Runnable {
            override fun run() {
                if (!running) return
                adapter?.let {
                    if (it.isEnabled) {
                        if (it.isDiscovering) it.cancelDiscovery()
                        it.startDiscovery()
                    }
                }
                discoveryHandler.postDelayed(this, 15000)
            }
        }
        discoveryHandler.post(cycle)
    }

    private fun broadcastChatMessage(sender: String, text: String) {
        val intent = Intent(ACTION_MESSAGE)
        intent.setPackage(packageName)
        intent.putExtra(EXTRA_SENDER, sender)
        intent.putExtra(EXTRA_TEXT, text)
        intent.putExtra(EXTRA_SYSTEM, false)
        sendBroadcast(intent)
    }

    private fun broadcastSystemMessage(text: String) {
        val intent = Intent(ACTION_MESSAGE)
        intent.setPackage(packageName)
        intent.putExtra(EXTRA_SENDER, "WAYP")
        intent.putExtra(EXTRA_TEXT, text)
        intent.putExtra(EXTRA_SYSTEM, true)
        sendBroadcast(intent)
    }

    private fun broadcastPeerCount() {
        val intent = Intent(ACTION_PEER_COUNT)
        intent.setPackage(packageName)
        intent.putExtra(EXTRA_PEER_COUNT, peers.size)
        sendBroadcast(intent)
        updateNotification(peers.size)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Wayp mesh", NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Keeps your Bluetooth mesh connection alive in the background."
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(peerCount: Int): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Wayp mesh active")
            .setContentText("Connected to $peerCount peer(s)")
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .build()

    private fun updateNotification(peerCount: Int) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(peerCount))
    }

    override fun onDestroy() {
        super.onDestroy()
        running = false
        isActive = false
        peers.values.forEach { it.close() }
    }
}
