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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File

data class NodeRuntimeState(
    val running: Boolean = false,
    val connected: Boolean = false,
    val muted: Boolean = false,
    val callActive: Boolean = false,
    val speakerphone: Boolean = true,
    val phase: String = "idle",
    val micLevel: Float = 0f,
    val userText: String = "",
    val assistantText: String = "",
    val statusText: String = "",
    val error: String = "",
)

internal data class NotificationSignature(
    val running: Boolean,
    val connected: Boolean,
    val callActive: Boolean,
    val phase: String,
    val muted: Boolean,
    val statusText: String,
    val error: String,
    val ringingReason: String = "",
)

internal fun NodeRuntimeState.notificationSignature(): NotificationSignature =
    NotificationSignature(
        running = running,
        connected = connected,
        callActive = callActive,
        phase = phase,
        muted = muted,
        statusText = statusText,
        error = error,
        ringingReason = if (phase.equals("ringing", ignoreCase = true) && !callActive) {
            statusText.ifBlank { assistantText }
        } else {
            ""
        },
    )

internal fun normalizeMicMeter(rms: Float, callActive: Boolean, muted: Boolean): Float {
    if (!callActive || muted || rms <= 0f || !rms.isFinite()) return 0f
    return (rms * 4.5f).coerceIn(0f, 1f)
}

internal interface NodeSessionHandle {
    fun triggerListen()
    fun stopListen()
    fun acceptCall()
    fun declineCall()
    fun toggleMute(): Boolean
    fun reportError(msg: String)
    fun stop()
}

internal data class SessionLaunchParams(
    val name: String,
    val title: String,
    val revision: String,
    val coreAddr: String,
    val key: String,
    val tlsPin: String,
    val filesRoot: String,
)

internal data class HudSnapshotData(
    val connected: Boolean = false,
    val muted: Boolean = false,
    val callActive: Boolean = false,
    val phase: String = "idle",
    val micLevel: Float = 0f,
    val userText: String = "",
    val assistantText: String = "",
    val statusText: String = "",
)

internal interface SessionCallbacks {
    fun onHud(snap: HudSnapshotData)
    fun onCallActive(active: Boolean)
}

private class GoBridgeSessionHandle(private val inner: Session) : NodeSessionHandle {
    override fun triggerListen() = inner.triggerListen()
    override fun stopListen() = inner.stopListen()
    override fun acceptCall() = inner.acceptCall()
    override fun declineCall() = inner.declineCall()
    override fun toggleMute(): Boolean = inner.toggleMute()
    override fun reportError(msg: String) = inner.reportError(msg)
    override fun stop() {
        inner.stop()
    }
}

class NodeForegroundService : Service() {
    companion object {
        const val ACTION_START = "ai.duq.node.action.START"
        const val ACTION_STOP = "ai.duq.node.action.STOP"
        const val ACTION_PUSH_TO_TALK = "ai.duq.node.action.PUSH_TO_TALK"
        const val ACTION_HANG_UP = "ai.duq.node.action.HANG_UP"
        const val ACTION_ACCEPT_CALL = "ai.duq.node.ACCEPT_CALL"
        const val ACTION_DECLINE_CALL = "ai.duq.node.DECLINE_CALL"
        const val ACTION_TOGGLE_MUTE = "ai.duq.node.action.TOGGLE_MUTE"
        const val ACTION_TOGGLE_SPEAKER = "ai.duq.node.action.TOGGLE_SPEAKER"
        const val ACTION_REPORT_ERROR = "ai.duq.node.action.REPORT_ERROR"
        const val EXTRA_FROM_BOOT = "from_boot"
        const val EXTRA_ERROR_MESSAGE = "error_message"

        private const val CHANNEL_ID = "duq_node_service"
        internal const val CALL_CHANNEL_ID = "duq_node_incoming_call"
        private const val NOTIFICATION_ID = 1001
        private const val CALL_WAKELOCK_TIMEOUT_MS = 60 * 60 * 1000L

        private val _state = MutableStateFlow(NodeRuntimeState())
        val state: StateFlow<NodeRuntimeState> = _state.asStateFlow()

        internal fun resetStateForTests() {
            _state.value = NodeRuntimeState()
        }

        fun start(context: Context, fromBoot: Boolean = false) {
            val intent = Intent(context, NodeForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_FROM_BOOT, fromBoot)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, NodeForegroundService::class.java).apply { action = ACTION_STOP },
                )
            }
        }

        fun pushToTalk(context: Context) {
            val intent = Intent(context, NodeForegroundService::class.java).apply {
                action = ACTION_PUSH_TO_TALK
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun hangUp(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, NodeForegroundService::class.java).apply { action = ACTION_HANG_UP },
                )
            }
        }

        fun acceptCall(context: Context) {
            val intent = Intent(context, NodeForegroundService::class.java).apply {
                action = ACTION_ACCEPT_CALL
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun declineCall(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, NodeForegroundService::class.java).apply { action = ACTION_DECLINE_CALL },
                )
            }
        }

        fun toggleMute(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, NodeForegroundService::class.java).apply { action = ACTION_TOGGLE_MUTE },
                )
            }
        }

        fun toggleSpeaker(context: Context) {
            runCatching {
                context.startService(
                    Intent(context, NodeForegroundService::class.java).apply { action = ACTION_TOGGLE_SPEAKER },
                )
            }
        }

        fun reportClientError(context: Context, message: String) {
            val trimmed = message.trim()
            if (trimmed.isEmpty() || !_state.value.running) return
            runCatching {
                context.startService(
                    Intent(context, NodeForegroundService::class.java).apply {
                        action = ACTION_REPORT_ERROR
                        putExtra(EXTRA_ERROR_MESSAGE, trimmed)
                    },
                )
            }
        }
    }

    private val serviceDispatcher = Dispatchers.IO.limitedParallelism(1)
    private val serviceScope = CoroutineScope(SupervisorJob() + serviceDispatcher)
    private val notificationLock = Any()

    private var session: NodeSessionHandle? = null
    private var audioBridge: AndroidAudioBridge? = null
    private var activeCreds: NodeCredentials? = null
    private var lastNotificationSignature: NotificationSignature? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    internal var cipherProviderOverride: NodeConfigStore.CipherProvider? = null
    internal var onNotificationPostedForTest: (() -> Unit)? = null
    internal var sessionStarter: (SessionLaunchParams, AndroidAudioBridge?, SessionCallbacks) -> NodeSessionHandle =
        { params, audio, callbacks ->
            val cfg = NodeConfig().apply {
                name = params.name
                title = params.title
                revision = params.revision
                coreAddr = params.coreAddr
                key = params.key
                tlsPin = params.tlsPin
                filesRoot = params.filesRoot
            }
            val listener = object : StatusListener {
                override fun onHud(event: HudEvent) {
                    callbacks.onHud(
                        HudSnapshotData(
                            connected = event.connected,
                            muted = event.muted,
                            callActive = event.callActive,
                            phase = event.phase,
                            micLevel = event.micLevel.toFloat(),
                            userText = event.userText,
                            assistantText = event.assistantText,
                            statusText = event.statusText,
                        ),
                    )
                }

                override fun onCallActive(active: Boolean) {
                    callbacks.onCallActive(active)
                }
            }
            GoBridgeSessionHandle(Bridge.startSession(cfg, audio, listener))
        }

    internal fun awaitIdleForTest() {
        runBlocking(serviceDispatcher) { }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                serviceScope.launch {
                    teardownSessionLocked()
                    _state.update { prev ->
                        NodeRuntimeState(
                            running = false,
                            callActive = false,
                            speakerphone = prev.speakerphone,
                            statusText = "Stopped",
                        )
                    }
                    synchronized(notificationLock) {
                        lastNotificationSignature = null
                    }
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_PUSH_TO_TALK -> {
                promoteForeground(callActive = hasRecordAudioPermission())
                serviceScope.launch {
                    ensureStarted()
                    if (!hasRecordAudioPermission()) {
                        val errMsg = "Microphone permission required"
                        _state.update { it.copy(error = errMsg) }
                        session?.reportError(errMsg)
                        updateNotification()
                        return@launch
                    }
                    audioBridge?.prepareCallAudio(_state.value.speakerphone)
                    session?.triggerListen()
                }
                return START_STICKY
            }
            ACTION_HANG_UP -> {
                _state.update { prev ->
                    prev.copy(
                        callActive = false,
                        phase = "idle",
                        micLevel = 0f,
                    )
                }
                serviceScope.launch {
                    session?.stopListen()
                    audioBridge?.stopCallAudio()
                    releaseLocks()
                    promoteForeground(callActive = false)
                }
                return START_STICKY
            }
            ACTION_ACCEPT_CALL -> {
                if (!hasRecordAudioPermission()) {
                    promoteForeground(callActive = false)
                    launchMainActivityForIncomingCallAccept()
                    serviceScope.launch {
                        ensureStarted()
                        val errMsg = "Microphone permission required"
                        _state.update { it.copy(error = errMsg) }
                        session?.reportError(errMsg)
                        updateNotification()
                    }
                    return START_STICKY
                }
                promoteToActiveCallService()
                serviceScope.launch {
                    ensureStarted()
                    audioBridge?.prepareCallAudio(_state.value.speakerphone)
                    acquireLocks()
                    session?.acceptCall()
                }
                return START_STICKY
            }
            ACTION_DECLINE_CALL -> {
                _state.update { prev ->
                    if (prev.phase.equals("ringing", ignoreCase = true) && !prev.callActive) {
                        prev.copy(phase = "idle", micLevel = 0f)
                    } else {
                        prev
                    }
                }
                updateNotification()
                serviceScope.launch {
                    session?.declineCall()
                }
                return START_STICKY
            }
            ACTION_REPORT_ERROR -> {
                val msg = intent.getStringExtra(EXTRA_ERROR_MESSAGE).orEmpty().trim()
                if (msg.isNotEmpty()) {
                    serviceScope.launch {
                        session?.reportError(msg)
                    }
                }
                return START_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                serviceScope.launch {
                    session?.toggleMute()
                }
                return START_STICKY
            }
            ACTION_TOGGLE_SPEAKER -> {
                val nextSpeaker = !_state.value.speakerphone
                _state.update { it.copy(speakerphone = nextSpeaker) }
                serviceScope.launch {
                    audioBridge?.setSpeakerphonePreferred(nextSpeaker)
                }
                return START_STICKY
            }
            else -> {
                promoteForeground(callActive = _state.value.callActive)
                serviceScope.launch { ensureStarted() }
                return START_STICKY
            }
        }
    }

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun configStore(): NodeConfigStore {
        val override = cipherProviderOverride
        return if (override != null) NodeConfigStore(this, override) else NodeConfigStore(this)
    }

    private fun promoteToActiveCallService() {
        promoteForeground(callActive = true)
    }

    private fun launchMainActivityForIncomingCallAccept() {
        runCatching {
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_ACCEPT_INCOMING_CALL
                    putExtra(MainActivity.EXTRA_ACCEPT_INCOMING_CALL, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
            )
        }
    }

    private fun promoteForeground(callActive: Boolean) {
        val snapshot = _state.value
        val notification = synchronized(notificationLock) {
            lastNotificationSignature = snapshot.notificationSignature()
            buildNotification(snapshot)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val serviceType = if (callActive && hasRecordAudioPermission() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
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
        val creds = configStore().load()
        if (creds == null) {
            teardownSessionLocked()
            _state.update { prev ->
                NodeRuntimeState(
                    running = false,
                    speakerphone = prev.speakerphone,
                    statusText = "Not paired",
                )
            }
            updateNotification()
            return
        }

        val hasMic = hasRecordAudioPermission()
        if (session != null) {
            val upgradedMic = hasMic && audioBridge == null
            val credsChanged = activeCreds != creds
            if (!upgradedMic && !credsChanged) {
                return
            }
            teardownSessionLocked()
        }

        val currentSpeaker = _state.value.speakerphone
        val bridge = if (hasMic) {
            AndroidAudioBridge(applicationContext, speakerphonePreferredInitial = currentSpeaker)
        } else {
            null
        }
        audioBridge = bridge

        val filesRoot = File(filesDir, "node-files").apply { mkdirs() }.absolutePath
        val launchParams = SessionLaunchParams(
            name = creds.name,
            title = creds.title,
            revision = BuildConfig.VERSION_NAME,
            coreAddr = creds.coreAddr,
            key = creds.nodeKey,
            tlsPin = creds.tlsPin,
            filesRoot = filesRoot,
        )
        _state.update { prev ->
            NodeRuntimeState(
                running = true,
                speakerphone = prev.speakerphone,
                statusText = "Connecting to ${creds.coreAddr}",
            )
        }
        updateNotification()

        runCatching {
            sessionStarter(
                launchParams,
                bridge,
                object : SessionCallbacks {
                    override fun onHud(snap: HudSnapshotData) {
                        handleHud(snap)
                    }

                    override fun onCallActive(active: Boolean) {
                        handleCallActive(active)
                    }
                },
            )
        }.onSuccess { started ->
            session = started
            activeCreds = creds
        }.onFailure { err ->
            bridge?.close()
            audioBridge = null
            activeCreds = null
            releaseLocks()
            _state.update { prev ->
                NodeRuntimeState(
                    running = false,
                    speakerphone = prev.speakerphone,
                    error = err.message ?: err.javaClass.simpleName,
                    statusText = "Connection failed",
                )
            }
            updateNotification()
        }
    }

    private fun handleHud(snap: HudSnapshotData) {
        _state.update { prev ->
            prev.copy(
                running = true,
                connected = snap.connected,
                muted = snap.muted,
                callActive = snap.callActive,
                phase = snap.phase.ifBlank { "idle" },
                micLevel = snap.micLevel,
                userText = snap.userText,
                assistantText = snap.assistantText,
                statusText = snap.statusText,
                error = "",
            )
        }
        updateNotification()
    }

    private fun handleCallActive(active: Boolean) {
        _state.update { prev ->
            prev.copy(
                callActive = active,
                phase = if (active) prev.phase else "idle",
                micLevel = if (active) prev.micLevel else 0f,
            )
        }
        if (active) {
            audioBridge?.prepareCallAudio(_state.value.speakerphone)
            acquireLocks()
            promoteForeground(callActive = true)
        } else {
            audioBridge?.stopCallAudio()
            releaseLocks()
            promoteForeground(callActive = false)
        }
    }

    private fun teardownSessionLocked() {
        val current = session
        session = null
        activeCreds = null
        audioBridge?.close()
        audioBridge = null
        releaseLocks()
        runCatching { current?.stop() }
    }

    override fun onDestroy() {
        val orphanSession = session
        val orphanAudio = audioBridge
        session = null
        audioBridge = null
        activeCreds = null
        orphanAudio?.close()
        releaseLocks()
        serviceScope.cancel()
        if (orphanSession != null) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { orphanSession.stop() }
            }
        }
        super.onDestroy()
    }

    private fun acquireLocks() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "duq:node")?.apply {
                    setReferenceCounted(false)
                    acquire(CALL_WAKELOCK_TIMEOUT_MS)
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
        val mgr = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Duq Node",
            NotificationManager.IMPORTANCE_LOW,
        )
        val callCh = NotificationChannel(
            CALL_CHANNEL_ID,
            "Incoming Calls",
            NotificationManager.IMPORTANCE_HIGH,
        )
        mgr?.createNotificationChannel(ch)
        mgr?.createNotificationChannel(callCh)
    }

    private fun updateNotification() {
        val snapshot = _state.value
        val signature = snapshot.notificationSignature()
        val notification = synchronized(notificationLock) {
            if (signature == lastNotificationSignature) {
                return
            }
            lastNotificationSignature = signature
            buildNotification(snapshot)
        }
        val mgr = getSystemService(NotificationManager::class.java)
        mgr?.notify(NOTIFICATION_ID, notification)
        onNotificationPostedForTest?.invoke()
    }

    private fun buildNotification(st: NodeRuntimeState): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        if (st.phase.equals("ringing", ignoreCase = true) && !st.callActive) {
            val acceptIntent = PendingIntent.getActivity(
                this,
                5,
                Intent(this, MainActivity::class.java).apply {
                    action = MainActivity.ACTION_ACCEPT_INCOMING_CALL
                    putExtra(MainActivity.EXTRA_ACCEPT_INCOMING_CALL, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val declineIntent = PendingIntent.getService(
                this,
                6,
                Intent(this, NodeForegroundService::class.java).apply { action = ACTION_DECLINE_CALL },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val callText = st.statusText.ifBlank { st.assistantText.ifBlank { "Incoming voice call" } }
            return NotificationCompat.Builder(this, CALL_CHANNEL_ID)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("Incoming call from Duq")
                .setContentText(callText)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setFullScreenIntent(openIntent, true)
                .setContentIntent(openIntent)
                .setOngoing(true)
                .addAction(0, "Accept", acceptIntent)
                .addAction(0, "Decline", declineIntent)
                .build()
        }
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
            .setOnlyAlertOnce(true)
            .setSilent(true)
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
