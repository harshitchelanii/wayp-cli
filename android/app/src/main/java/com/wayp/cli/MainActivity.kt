package com.wayp.cli

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var chatLog: TextView
    private lateinit var chatScrollView: ScrollView
    private lateinit var messageInput: EditText
    private lateinit var peerCountText: TextView

    private var meshService: MeshService? = null
    private var bound = false
    private var meshStarted = false
    private var nickname: String = ""

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            meshService = (service as MeshService.LocalBinder).getService()
            bound = true
            meshService?.start(nickname)
            refreshPeerCount()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            meshService = null
            bound = false
        }
    }

    private val messageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                MeshService.ACTION_MESSAGE -> {
                    val sender = intent.getStringExtra(MeshService.EXTRA_SENDER) ?: return
                    val text = intent.getStringExtra(MeshService.EXTRA_TEXT) ?: return
                    val isSystem = intent.getBooleanExtra(MeshService.EXTRA_SYSTEM, false)
                    appendToChat(sender, text, isSystem)
                }
                MeshService.ACTION_PEER_COUNT -> {
                    val count = intent.getIntExtra(MeshService.EXTRA_PEER_COUNT, 0)
                    peerCountText.text = if (count == 1) "1 peer" else "$count peers"
                }
            }
        }
    }

    private val requestPermissions = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            startMesh()
        } else {
            Toast.makeText(this, "Bluetooth permissions are required for wayp to work.", Toast.LENGTH_LONG).show()
        }
    }

    private val requestDiscoverable = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { /* result code is the granted duration in seconds, or RESULT_CANCELED if declined */ }

    /** Keeps this phone visible to inquiry scans, like the ones mesh.c runs on the desktop side. */
    private fun requestDiscoverable() {
        val intent = Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
        intent.putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300)
        requestDiscoverable.launch(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = getSharedPreferences("wayp_prefs", Context.MODE_PRIVATE)

        chatLog = findViewById(R.id.chatLog)
        chatScrollView = findViewById(R.id.chatScrollView)
        messageInput = findViewById(R.id.messageInput)
        peerCountText = findViewById(R.id.peerCountText)

        findViewById<Button>(R.id.sendButton).setOnClickListener { sendTypedMessage() }
        messageInput.setOnEditorActionListener { _, actionId, event ->
            val isSend = actionId == EditorInfo.IME_ACTION_SEND ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (isSend) {
                sendTypedMessage()
                true
            } else {
                false
            }
        }

        val savedNickname = prefs.getString("nickname", null)
        if (savedNickname.isNullOrBlank()) {
            promptForNickname()
        } else {
            nickname = savedNickname
            ensurePermissionsThenStart()
        }
    }

    private fun promptForNickname() {
        val input = EditText(this)
        input.hint = "Pick a nickname"

        AlertDialog.Builder(this)
            .setTitle("Welcome to Wayp")
            .setMessage("This nickname is remembered so you won't need to enter it again.")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("Start") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(this, "Nickname cannot be empty.", Toast.LENGTH_SHORT).show()
                    promptForNickname()
                } else {
                    nickname = name
                    prefs.edit().putString("nickname", name).apply()
                    ensurePermissionsThenStart()
                }
            }
            .show()
    }

    private fun neededPermissions(): Array<String> {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            permissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            permissions.add(Manifest.permission.BLUETOOTH)
            permissions.add(Manifest.permission.BLUETOOTH_ADMIN)
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return permissions.toTypedArray()
    }

    private fun hasPermissions(): Boolean =
        neededPermissions().all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun ensurePermissionsThenStart() {
        if (hasPermissions()) {
            startMesh()
        } else {
            requestPermissions.launch(neededPermissions())
        }
    }

    @Suppress("MissingPermission")
    private fun startMesh() {
        if (meshStarted) return // guards against duplicate starts within this Activity instance
        meshStarted = true

        val intent = Intent(this, MeshService::class.java)

        if (MeshService.isActive) {
            // Service already running (e.g. the Activity got recreated by the
            // OEM's window manager while mesh was active) — just rebind,
            // never call startForegroundService() a second time: each call
            // expects its own matching startForeground(), and the singleton
            // service only makes that call once, so a second call times out
            // and crashes the app.
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
            return
        }

        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null) {
            appendToChat("WAYP", "This device has no Bluetooth hardware.", true)
            return
        }
        if (!adapter.isEnabled) {
            appendToChat("WAYP", "Turn on Bluetooth, then reopen the app.", true)
            return
        }

        appendToChat("WAYP", "Connected as $nickname. Scanning for nearby wayp peers...", true)

        requestDiscoverable()
        scheduleDiscoverableRefresh()

        startForegroundService(intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private val discoverableHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Classic Bluetooth discoverability expires after ~300s, so keep renewing it
        while the app is in the foreground, instead of asking the user to redo it. */
    private fun scheduleDiscoverableRefresh() {
        discoverableHandler.postDelayed({
            if (!isFinishing) {
                requestDiscoverable()
                scheduleDiscoverableRefresh()
            }
        }, 290_000)
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(MeshService.ACTION_MESSAGE)
            addAction(MeshService.ACTION_PEER_COUNT)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(messageReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(messageReceiver, filter)
        }
        // Broadcasts sent while we were backgrounded were missed, so pull the
        // real current count now instead of trusting whatever was last shown.
        refreshPeerCount()
    }

    private fun refreshPeerCount() {
        val count = meshService?.peerCount() ?: return
        peerCountText.text = if (count == 1) "1 peer" else "$count peers"
    }

    override fun onStop() {
        super.onStop()
        try { unregisterReceiver(messageReceiver) } catch (_: Exception) {}
    }

    private fun appendToChat(sender: String, text: String, isSystem: Boolean) {
        runOnUiThread {
            val line = if (isSystem) "• $text" else "$sender: $text"
            chatLog.append(if (chatLog.text.isEmpty()) line else "\n$line")
            chatScrollView.post { chatScrollView.fullScroll(android.view.View.FOCUS_DOWN) }
        }
    }

    private fun sendTypedMessage() {
        val text = messageInput.text.toString().trim()
        if (text.isEmpty()) return

        messageInput.setText("")
        appendToChat(nickname, text, false)
        meshService?.sendLocalMessage(text)
    }

    override fun onDestroy() {
        super.onDestroy()
        discoverableHandler.removeCallbacksAndMessages(null)
        if (bound) {
            unbindService(serviceConnection)
            bound = false
        }
    }
}
