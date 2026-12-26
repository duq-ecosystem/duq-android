package ai.duq.node

import ai.duq.node.bridge.Bridge
import ai.duq.node.bridge.HudEvent
import ai.duq.node.bridge.NodeConfig
import ai.duq.node.bridge.Session
import ai.duq.node.bridge.StatusListener
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.Executors

data class NodeRuntimeState(
    val running: Boolean = false,
    val connected: Boolean = false,
    val muted: Boolean = false,
    val callActive: Boolean = false,
    val phase: String = "idle",
    val micLevel: Float = 0f,
    val userText: String = "",
    val assistantText: String = "",
    val statusText: String = "",
    val error: String = "",
)

class NodeForegroundService : Service() {
    companion object {
        const val ACTION_START = "ai.duq.node.action.START"
        const val ACTION_STOP = "ai.duq.node.action.STOP"
        const val ACTION_PUSH_TO_TALK = "ai.duq.node.action.PUSH_TO_TALK"
        const val ACTION_HANG_UP = "ai.duq.node.action.HANG_UP"
        const val ACTION_TOGGLE_MUTE = "ai.duq.node.action.TOGGLE_MUTE"
        const val EXTRA_FROM_BOOT = "from_boot"

        private const val CHANNEL_ID = "duq_node_service"
        private const val NOTIFICATION_ID = 1001

        private val _state = MutableStateFlow(NodeRuntimeState())
        val state: StateFlow<NodeRuntimeState> = _state.asStateFlow()

        fun start(context: Context, fromBoot: Boolean = false) {
            val intent = Intent(context, NodeForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_FROM_BOOT, fromBoot)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, NodeForegroundService::class.java).apply { action = ACTION_STOP },
            )
        }

        fun pushToTalk(context: Context) {
            context.startService(
                Intent(context, NodeForegroundService::class.java).apply { action = ACTION_PUSH_TO_TALK },
            )
        }

        fun hangUp(context: Context) {
            context.startService(
                Intent(context, NodeForegroundService::class.java).apply { action = ACTION_HANG_UP },
            )
        }

        fun toggleMute(context: Context) {
            context.startService(
                Intent(context, NodeForegroundService::class.java).apply { action = ACTION_TOGGLE_MUTE },
            )
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private var session: Session? = null
    private var audioBridge: AndroidAudioBridge? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopNode()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PUSH_TO_TALK -> {
                executor.execute { session?.triggerListen() }
                return START_STICKY
            }
            ACTION_HANG_UP -> {
                executor.execute { session?.stopListen() }
                return START_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                executor.execute { session?.toggleMute() }
                return START_STICKY
            }
            else -> {
                promoteForeground(callActive = _state.value.callActive)
                executor.execute { ensureStarted() }
                return START_STICKY
            }
        }
    }

    private fun promoteForeground(callActive: Boolean) {
        val notification = buildNotification(_state.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val serviceType = if (callActive && hasMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            runCatching {
                startForeground(NOTIFICATION_ID, notification, serviceType)
            }.onFailure {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun ensureStarted() {
        if (session != null) return
        val creds = NodeConfigStore(this).load()
        if (creds == null) {
            _state.value = NodeRuntimeState(running = false, statusText = "Not paired")
            updateNotification()
            return
        }
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val bridge = if (hasMic) AndroidAudioBridge() else null
        audioBridge = bridge

        val filesRoot = File(filesDir, "node-files").apply { mkdirs() }.absolutePath
        val cfg = NodeConfig().apply {
            name = creds.name
            title = creds.title
            revision = BuildConfig.VERSION_NAME
            coreAddr = creds.coreAddr
            key = creds.nodeKey
            tlsPin = creds.tlsPin
            this.filesRoot = filesRoot
        }
        _state.value = NodeRuntimeState(running = true, statusText = "Connecting to ${creds.coreAddr}")
        updateNotification()

        runCatching {
            Bridge.startSession(
                cfg,
                bridge,
                object : StatusListener {
                    override fun onHud(event: HudEvent) {
                        handleHud(event)
                    }

                    override fun onCallActive(active: Boolean) {
                        handleCallActive(active)
                    }
                },
            )
        }.onSuccess { started ->
            session = started
        }.onFailure { err ->
            bridge?.close()
            audioBridge = null
            releaseLocks()
            _state.value = NodeRuntimeState(
                running = false,
                error = err.message ?: err.javaClass.simpleName,
                statusText = "Connection failed",
            )
            updateNotification()
        }
    }

    private fun handleHud(snap: HudEvent) {
        _state.value = _state.value.copy(
            running = true,
            connected = snap.connected,
            muted = snap.muted,
            callActive = snap.callActive,
            phase = snap.phase.ifBlank { "idle" },
            micLevel = snap.micLevel.toFloat(),
            userText = snap.userText,
            assistantText = snap.assistantText,
            statusText = snap.statusText,
            error = "",
        )
        updateNotification()
    }

    private fun handleCallActive(active: Boolean) {
        _state.value = _state.value.copy(
            callActive = active,
            phase = if (active) _state.value.phase else "idle",
            micLevel = if (active) _state.value.micLevel else 0f,
        )
        if (active) {
            acquireLocks()
            promoteForeground(callActive = true)
        } else {
            audioBridge?.stopCapture()
            audioBridge?.stopPlayback()
            releaseLocks()
            promoteForeground(callActive = false)
        }
        updateNotification()
    }

    private fun stopNode() {
        val current = session
        session = null
        audioBridge?.close()
        audioBridge = null
        executor.execute {
            runCatching { current?.stop() }
        }
        releaseLocks()
        _state.value = NodeRuntimeState(running = false, callActive = false, statusText = "Stopped")
    }

    override fun onDestroy() {
        stopNode()
        executor.shutdownNow()
        super.onDestroy()
    }

    private fun acquireLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "duq:node")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "duq:node")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        wifiLock = null
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Duq Node",
                NotificationManager.IMPORTANCE_LOW,
            )
            mgr?.createNotificationChannel(ch)
        }
    }

    private fun updateNotification() {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr?.notify(NOTIFICATION_ID, buildNotification(_state.value))
    }

    private fun buildNotification(st: NodeRuntimeState): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val pttIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, NodeForegroundService::class.java).apply { action = ACTION_PUSH_TO_TALK },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val hangUpIntent = PendingIntent.getService(
            this,
            4,
            Intent(this, NodeForegroundService::class.java).apply { action = ACTION_HANG_UP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val muteIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, NodeForegroundService::class.java).apply { action = ACTION_TOGGLE_MUTE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, NodeForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val summary = when {
            st.error.isNotBlank() -> st.error
            st.callActive -> "On call with Duq · ${st.phase}${if (st.muted) " (muted)" else ""}"
            st.connected -> "Idle · connected"
            st.statusText.isNotBlank() -> st.statusText
            else -> "Connecting"
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("Duq Node")
            .setContentText(summary)
            .setContentIntent(openIntent)
            .setOngoing(true)
        if (st.callActive) {
            builder.addAction(0, "Hang up", hangUpIntent)
            builder.addAction(0, if (st.muted) "Unmute" else "Mute", muteIntent)
        } else {
            builder.addAction(0, "Call Duq", pttIntent)
        }
        builder.addAction(0, "Stop", stopIntent)
        return builder.build()
    }
}
