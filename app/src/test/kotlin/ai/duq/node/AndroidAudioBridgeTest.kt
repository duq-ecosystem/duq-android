package ai.duq.node

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.AudioDeviceInfoBuilder
import java.io.EOFException

@RunWith(RobolectricTestRunner::class)
class AndroidAudioBridgeTest {
    @Test
    @Config(sdk = [30])
    fun prepareAndStopCallAudioManagesModeFocusAndSpeakerphoneApi30() {
        val ctx = RuntimeEnvironment.getApplication()
        val audioManager = ctx.getSystemService(AudioManager::class.java)
        val shadowAm = shadowOf(audioManager)
        audioManager.mode = AudioManager.MODE_NORMAL
        @Suppress("DEPRECATION")
        audioManager.isSpeakerphoneOn = false

        val bridge = AndroidAudioBridge(ctx, speakerphonePreferredInitial = true)
        assertFalse(bridge.isCallAudioPrepared())
        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)
        assertNull(shadowAm.lastAudioFocusRequest)

        bridge.prepareCallAudio(speakerphonePreferred = true)
        assertTrue(bridge.isCallAudioPrepared())
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)
        @Suppress("DEPRECATION")
        assertTrue(audioManager.isSpeakerphoneOn)
        val focusReq = shadowAm.lastAudioFocusRequest
        assertNotNull(focusReq)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT, focusReq.durationHint)
        assertEquals(
            AudioAttributes.USAGE_VOICE_COMMUNICATION,
            focusReq.audioFocusRequest.audioAttributes.usage,
        )

        bridge.setSpeakerphonePreferred(false)
        assertFalse(bridge.isSpeakerphonePreferred())
        @Suppress("DEPRECATION")
        assertFalse(audioManager.isSpeakerphoneOn)

        bridge.stopCallAudio()
        assertFalse(bridge.isCallAudioPrepared())
        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)
        @Suppress("DEPRECATION")
        assertFalse(audioManager.isSpeakerphoneOn)
        assertNotNull(shadowAm.lastAbandonedAudioFocusRequest)
    }

    @Test
    @Config(sdk = [34])
    fun prepareAndStopCallAudioSelectsCommunicationDeviceAndPrefersExternalHeadsetApi34() {
        val ctx = RuntimeEnvironment.getApplication()
        val audioManager = ctx.getSystemService(AudioManager::class.java)
        val shadowAm = shadowOf(audioManager)
        val earpiece = AudioDeviceInfoBuilder.newBuilder()
            .setType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
            .build()
        val speaker = AudioDeviceInfoBuilder.newBuilder()
            .setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            .build()
        shadowAm.setAvailableCommunicationDevices(listOf(earpiece, speaker))

        val bridge = AndroidAudioBridge(ctx, speakerphonePreferredInitial = true)
        bridge.prepareCallAudio(speakerphonePreferred = true)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)
        assertEquals(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, audioManager.communicationDevice?.type)

        bridge.setSpeakerphonePreferred(false)
        assertEquals(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, audioManager.communicationDevice?.type)

        // When an external headset is available, it takes priority over speakerphone preference
        val bleHeadset = AudioDeviceInfoBuilder.newBuilder()
            .setType(AudioDeviceInfo.TYPE_BLE_HEADSET)
            .build()
        shadowAm.setAvailableCommunicationDevices(listOf(earpiece, speaker, bleHeadset))
        bridge.setSpeakerphonePreferred(true)
        assertEquals(AudioDeviceInfo.TYPE_BLE_HEADSET, audioManager.communicationDevice?.type)

        bridge.stopCallAudio()
        assertNull(audioManager.communicationDevice)
        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)
        assertNotNull(shadowAm.lastAbandonedAudioFocusRequest)
    }

    @Test
    @Config(sdk = [34])
    fun closeRestoresAudioStateAndThrowsCleanEofOnRead() {
        val ctx = RuntimeEnvironment.getApplication()
        val audioManager = ctx.getSystemService(AudioManager::class.java)
        val bridge = AndroidAudioBridge(ctx)
        bridge.prepareCallAudio(true)
        assertEquals(AudioManager.MODE_IN_COMMUNICATION, audioManager.mode)

        bridge.close()
        assertFalse(bridge.isCallAudioPrepared())
        assertEquals(AudioManager.MODE_NORMAL, audioManager.mode)
        assertThrows(EOFException::class.java) {
            bridge.readPCM(ByteArray(OpusAudioCodec.FRAME_BYTES))
        }
        // writePCM after close is a safe no-op
        bridge.writePCM(ByteArray(OpusAudioCodec.FRAME_BYTES))
    }
}
