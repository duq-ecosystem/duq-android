package ai.duq.node

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.media.AudioManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NodeForegroundServiceTest {
    private val plainCipher = object : NodeConfigStore.CipherProvider {
        override fun encrypt(plain: ByteArray): ByteArray = plain
        override fun decrypt(ciphertext: ByteArray): ByteArray = ciphertext
    }

    @Before
    fun setUp() {
        NodeForegroundService.resetStateForTests()
    }

    @After
    fun tearDown() {
        NodeForegroundService.resetStateForTests()
    }

    @Test
    fun notificationSignatureIgnoresMicLevelAndTranscriptDeltas() {
        val base = NodeRuntimeState(
            running = true,
            connected = true,
            callActive = true,
            phase = "listening",
            micLevel = 0.05f,
            userText = "Привет",
            assistantText = "",
        )
        val nextFrame = base.copy(
            micLevel = 0.42f,
            userText = "Привет, Дак!",
            assistantText = "Слушаю тебя",
            speakerphone = false,
        )
        assertEquals(base.notificationSignature(), nextFrame.notificationSignature())

        val phaseChanged = nextFrame.copy(phase = "thinking")
        assertFalse(base.notificationSignature() == phaseChanged.notificationSignature())

        val ringingA = NodeRuntimeState(
            running = true,
            connected = true,
            callActive = false,
            phase = "ringing",
            statusText = "Reminder: standup",
        )
        val ringingB = ringingA.copy(statusText = "Reminder: call mom")
        assertFalse(ringingA.notificationSignature() == ringingB.notificationSignature())

        val ringingAssistant = ringingA.copy(statusText = "", assistantText = "Calendar alert")
        assertFalse(ringingA.notificationSignature() == ringingAssistant.notificationSignature())
    }

    @Test
    fun serviceUpgradesSessionWhenRecordAudioGrantedAndDeduplicatesHudNotifications() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = shadowOf(app)
        shadowApp.denyPermissions(Manifest.permission.RECORD_AUDIO)

        NodeConfigStore(app, plainCipher).save(
            NodeCredentials(
                id = "node-1",
                name = "pixel-9",
                title = "Pixel 9",
                coreAddr = "duq.example.com:9090",
                nodeKey = "a".repeat(64),
                tlsPin = "sha256/pin",
                clientOrigin = "https://duq.example.com",
            ),
        )

        class FakeHandle : NodeSessionHandle {
            var triggerCount = 0
            var stopListenCount = 0
            var acceptCount = 0
            var declineCount = 0
            var stopCount = 0
            var muted = false
            val reportedErrors = CopyOnWriteArrayList<String>()
            override fun triggerListen() {
                triggerCount++
            }
            override fun stopListen() {
                stopListenCount++
            }
            override fun acceptCall() {
                acceptCount++
            }
            override fun declineCall() {
                declineCount++
            }
            override fun toggleMute(): Boolean {
                muted = !muted
                return muted
            }
            override fun reportError(msg: String) {
                reportedErrors.add(msg)
            }
            override fun stop() {
                stopCount++
            }
        }

        val startedAudios = CopyOnWriteArrayList<AndroidAudioBridge?>()
        val startedHandles = CopyOnWriteArrayList<FakeHandle>()
        var latestCallbacks: SessionCallbacks? = null
        val notifyCounter = AtomicInteger(0)

        val controller = Robolectric.buildService(NodeForegroundService::class.java).create()
        val service = controller.get()
        service.cipherProviderOverride = plainCipher
        service.onNotificationPostedForTest = { notifyCounter.incrementAndGet() }
        service.sessionStarter = { _: SessionLaunchParams, audio: AndroidAudioBridge?, cb: SessionCallbacks ->
            startedAudios.add(audio)
            latestCallbacks = cb
            FakeHandle().also { startedHandles.add(it) }
        }

        // 1. First start WITHOUT RECORD_AUDIO -> session starts with audio == null
        service.onStartCommand(Intent(app, NodeForegroundService::class.java).apply {
            action = NodeForegroundService.ACTION_START
        }, 0, 1)
        service.awaitIdleForTest()

        assertEquals(1, startedAudios.size)
        assertNull("Without RECORD_AUDIO, initial session has null audioBridge", startedAudios[0])

        // 2. User grants RECORD_AUDIO and triggers Call Duq -> session MUST restart with AndroidAudioBridge and triggerListen!
        shadowApp.grantPermissions(Manifest.permission.RECORD_AUDIO)
        service.onStartCommand(Intent(app, NodeForegroundService::class.java).apply {
            action = NodeForegroundService.ACTION_PUSH_TO_TALK
        }, 0, 2)
        service.awaitIdleForTest()

        assertEquals("Old mic-less session must be stopped", 1, startedHandles[0].stopCount)
        assertEquals("Service must create upgraded session with audio", 2, startedAudios.size)
        assertNotNull("Upgraded session must attach AndroidAudioBridge", startedAudios[1])
        assertEquals("Call Duq must trigger listen on upgraded session", 1, startedHandles[1].triggerCount)

        // 3. Simulate active call + 40 rapid micLevel / subtitle HUD updates -> notification must NOT spam 40 times
        val listener = requireNotNull(latestCallbacks)
        listener.onCallActive(true)
        val audioManager = app.getSystemService(AudioManager::class.java)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)

        val beforeBurst = notifyCounter.get()
        for (i in 1..40) {
            listener.onHud(
                HudSnapshotData(
                    connected = true,
                    callActive = true,
                    phase = "listening",
                    muted = false,
                    micLevel = (i % 10) * 0.05f,
                    userText = "word $i",
                    assistantText = "reply $i",
                ),
            )
        }
        val afterListeningBurst = notifyCounter.get()
        assertEquals(
            "40 HUD frames in same 'listening' phase must post at most 1 notification update",
            1,
            afterListeningBurst - beforeBurst,
        )

        // Verify Notification has FLAG_ONLY_ALERT_ONCE
        val nm = app.getSystemService(NotificationManager::class.java)
        val activeNotif = shadowOf(nm).allNotifications.last()
        assertTrue((activeNotif.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0)

        // 4. ACTION_REPORT_ERROR forwards client error to session.reportError
        service.onStartCommand(Intent(app, NodeForegroundService::class.java).apply {
            action = NodeForegroundService.ACTION_REPORT_ERROR
            putExtra(NodeForegroundService.EXTRA_ERROR_MESSAGE, "AudioTrack write error (-3)")
        }, 0, 3)
        service.awaitIdleForTest()
        assertEquals(listOf("AudioTrack write error (-3)"), startedHandles[1].reportedErrors)

        // 5. ACTION_HANG_UP immediately clears callActive, invokes session.stopListen, and restores MODE_NORMAL
        service.onStartCommand(Intent(app, NodeForegroundService::class.java).apply {
            action = NodeForegroundService.ACTION_HANG_UP
        }, 0, 4)
        assertFalse("ACTION_HANG_UP must clear callActive synchronously", NodeForegroundService.state.value.callActive)
        service.awaitIdleForTest()
        assertEquals(1, startedHandles[1].stopListenCount)
        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)

        // 6. Stop service
        service.onStartCommand(Intent(app, NodeForegroundService::class.java).apply {
            action = NodeForegroundService.ACTION_STOP
        }, 0, 5)
        service.awaitIdleForTest()
        assertFalse(NodeForegroundService.state.value.running)
        controller.destroy()
    }

    @Test
    fun normalizeMicMeterScalesSpeechAndZeroesWhenIdleOrMuted() {
        assertEquals(0f, normalizeMicMeter(0.2f, callActive = false, muted = false), 0.001f)
        assertEquals(0f, normalizeMicMeter(0.2f, callActive = true, muted = true), 0.001f)
        assertTrue(normalizeMicMeter(0.12f, callActive = true, muted = false) > 0.3f)
        assertEquals(1f, normalizeMicMeter(0.9f, callActive = true, muted = false), 0.001f)
    }

    @Test
    fun incomingCallRingingBuildsCallNotificationAndHandlesAcceptAndDecline() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = shadowOf(app)
        shadowApp.grantPermissions(Manifest.permission.RECORD_AUDIO)

        NodeConfigStore(app, plainCipher).save(
            NodeCredentials(
                id = "node-1",
                name = "pixel-9",
                title = "Pixel 9",
                coreAddr = "duq.example.com:9090",
                nodeKey = "a".repeat(64),
                tlsPin = "sha256/pin",
                clientOrigin = "https://duq.example.com",
            ),
        )

        class FakeHandle : NodeSessionHandle {
            var acceptCount = 0
            var declineCount = 0
            override fun triggerListen() {}
            override fun stopListen() {}
            override fun acceptCall() {
                acceptCount++
            }
            override fun declineCall() {
                declineCount++
            }
            override fun toggleMute(): Boolean = false
            override fun reportError(msg: String) {}
            override fun stop() {}
        }

        val handles = CopyOnWriteArrayList<FakeHandle>()
        var latestCallbacks: SessionCallbacks? = null
        val controller = Robolectric.buildService(NodeForegroundService::class.java).create()
        val service = controller.get()
        service.cipherProviderOverride = plainCipher
        service.sessionStarter = { _, _, cb ->
            latestCallbacks = cb
            FakeHandle().also { handles.add(it) }
        }

        service.onStartCommand(Intent(app, NodeForegroundService::class.java).apply {
            action = NodeForegroundService.ACTION_START
        }, 0, 1)
        service.awaitIdleForTest()

        val cb = requireNotNull(latestCallbacks)
        cb.onHud(
            HudSnapshotData(
                connected = true,
                callActive = false,
                phase = "ringing",
                statusText = "Morning brief ready",
            ),
        )

        val nm = app.getSystemService(NotificationManager::class.java)
        val callChannel = nm.getNotificationChannel(NodeForegroundService.CALL_CHANNEL_ID)
        assertNotNull(callChannel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, callChannel.importance)

        val notif = shadowOf(nm).allNotifications.last()
        assertEquals(NodeForegroundService.CALL_CHANNEL_ID, notif.channelId)
        assertEquals(Notification.CATEGORY_CALL, notif.category)
        assertNotNull(notif.fullScreenIntent)
        assertEquals("Incoming call from Duq", notif.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Morning brief ready", notif.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(listOf("Accept", "Decline"), notif.actions.map { it.title.toString() })

        // Decline clears ringing phase and calls session.declineCall()
        service.onStartCommand(Intent(app, NodeForegroundService::class.java).apply {
            action = NodeForegroundService.ACTION_DECLINE_CALL
        }, 0, 2)
        assertEquals("idle", NodeForegroundService.state.value.phase)
        service.awaitIdleForTest()
        assertEquals(1, handles[0].declineCount)

        // Accept with RECORD_AUDIO granted configures audio mode and calls session.acceptCall()
        service.onStartCommand(Intent(app, NodeForegroundService::class.java).apply {
            action = NodeForegroundService.ACTION_ACCEPT_CALL
        }, 0, 3)
        service.awaitIdleForTest()
        val audioManager = app.getSystemService(AudioManager::class.java)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)
        assertEquals(1, handles[0].acceptCount)

        // Accept without RECORD_AUDIO launches MainActivity for permission and does not accept yet
        shadowApp.denyPermissions(Manifest.permission.RECORD_AUDIO)
        service.onStartCommand(Intent(app, NodeForegroundService::class.java).apply {
            action = NodeForegroundService.ACTION_ACCEPT_CALL
        }, 0, 4)
        service.awaitIdleForTest()
        assertEquals(1, handles[0].acceptCount)
        val startedActivity = shadowApp.nextStartedActivity
        assertNotNull(startedActivity)
        assertTrue(startedActivity.getBooleanExtra(MainActivity.EXTRA_ACCEPT_INCOMING_CALL, false))

        service.onStartCommand(Intent(app, NodeForegroundService::class.java).apply {
            action = NodeForegroundService.ACTION_STOP
        }, 0, 5)
        service.awaitIdleForTest()
        controller.destroy()
    }
}
