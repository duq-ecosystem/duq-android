package ai.duq.node

import ai.duq.node.bridge.AudioBridge
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.MicrophoneDirection
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.EOFException
import java.util.concurrent.atomic.AtomicBoolean

class AndroidAudioBridge(
    context: Context,
    speakerphonePreferredInitial: Boolean = true,
) : AudioBridge {
    companion object {
        private val VOICE_ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()

        private val WIRED_OR_USB_HEADSET_TYPES = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
        )
    }

    private val audioManager: AudioManager? =
        context.applicationContext.getSystemService(AudioManager::class.java)
    private val codec = OpusAudioCodec()
    private val closed = AtomicBoolean(false)
    private val capturing = AtomicBoolean(false)
    private val playing = AtomicBoolean(false)

    private val sessionLock = Any()
    private val recordLock = Any()
    private val playLock = Any()

    private var callAudioPrepared = false
    private var previousAudioMode = AudioManager.MODE_NORMAL
    private var previousSpeakerphoneOn = false
    private var bluetoothScoStarted = false
    private var audioFocusRequest: AudioFocusRequest? = null

    @Volatile
    private var speakerphonePreferred: Boolean = speakerphonePreferredInitial

    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var audioTrack: AudioTrack? = null

    fun isSpeakerphonePreferred(): Boolean = speakerphonePreferred

    fun isCallAudioPrepared(): Boolean = synchronized(sessionLock) { callAudioPrepared }

    fun setSpeakerphonePreferred(enabled: Boolean) {
        synchronized(sessionLock) {
            speakerphonePreferred = enabled
            if (callAudioPrepared) {
                applyAudioRouteLocked()
            }
        }
    }

    fun prepareCallAudio(speakerphonePreferred: Boolean = this.speakerphonePreferred) {
        if (closed.get()) return
        synchronized(sessionLock) {
            if (closed.get()) return
            this.speakerphonePreferred = speakerphonePreferred
            val am = audioManager
            if (!callAudioPrepared) {
                previousAudioMode = am?.mode ?: AudioManager.MODE_NORMAL
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                    @Suppress("DEPRECATION")
                    previousSpeakerphoneOn = am?.isSpeakerphoneOn ?: false
                }
                val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(VOICE_ATTRIBUTES)
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener { }
                    .build()
                runCatching { am?.requestAudioFocus(focusReq) }
                audioFocusRequest = focusReq
                runCatching { am?.mode = AudioManager.MODE_IN_COMMUNICATION }
                callAudioPrepared = true
            }
            applyAudioRouteLocked()
        }
    }

    private fun applyAudioRouteLocked() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            applyAudioRouteApi31Locked(am)
        } else {
            val outputs = runCatching { am.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull().orEmpty()
            val hasBtSco = outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            val hasWired = outputs.any { it.type in WIRED_OR_USB_HEADSET_TYPES }
            @Suppress("DEPRECATION")
            when {
                hasBtSco -> {
                    if (!bluetoothScoStarted) {
                        runCatching { am.startBluetoothSco() }
                        bluetoothScoStarted = true
                    }
                    runCatching { am.isSpeakerphoneOn = false }
                }
                hasWired -> {
                    runCatching { am.isSpeakerphoneOn = false }
                }
                else -> {
                    runCatching { am.isSpeakerphoneOn = speakerphonePreferred }
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun applyAudioRouteApi31Locked(am: AudioManager) {
        val externalTypes = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
        )
        val devices = runCatching { am.availableCommunicationDevices }.getOrDefault(emptyList())
        val external = externalTypes.firstNotNullOfOrNull { desiredType ->
            devices.firstOrNull { it.type == desiredType }
        }
        val target = external ?: run {
            val builtinType = if (speakerphonePreferred) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            } else {
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
            }
            devices.firstOrNull { it.type == builtinType }
        }
        if (target != null) {
            runCatching { am.setCommunicationDevice(target) }
        }
    }

    fun stopCallAudio() {
        stopCapture()
        stopPlayback()
        synchronized(sessionLock) {
            if (!callAudioPrepared) return
            val am = audioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching { am?.clearCommunicationDevice() }
            } else {
                @Suppress("DEPRECATION")
                run {
                    if (bluetoothScoStarted) {
                        runCatching { am?.stopBluetoothSco() }
                        bluetoothScoStarted = false
                    }
                    runCatching { am?.isSpeakerphoneOn = previousSpeakerphoneOn }
                }
            }
            runCatching { am?.mode = previousAudioMode }
            audioFocusRequest?.let { req ->
                runCatching { am?.abandonAudioFocusRequest(req) }
            }
            audioFocusRequest = null
            callAudioPrepared = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureRecorder(): AudioRecord {
        if (!isCallAudioPrepared()) {
            prepareCallAudio()
        }
        synchronized(recordLock) {
            if (closed.get()) throw EOFException("audio bridge closed")
            audioRecord?.let { return it }
            val minBuf = AudioRecord.getMinBufferSize(
                OpusAudioCodec.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(OpusAudioCodec.FRAME_BYTES * 8)

            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                OpusAudioCodec.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf,
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                throw IllegalStateException("AudioRecord failed to initialize")
            }
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = runCatching {
                    AcousticEchoCanceler.create(rec.audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            }
            if (NoiseSuppressor.isAvailable()) {
                noiseSuppressor = runCatching {
                    NoiseSuppressor.create(rec.audioSessionId)?.apply { enabled = true }
                }.getOrNull()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    rec.setPreferredMicrophoneDirection(MicrophoneDirection.MIC_DIRECTION_TOWARDS_USER)
                }
            }
            rec.startRecording()
            capturing.set(true)
            audioRecord = rec
            return rec
        }
    }

    private fun ensurePlayer(): AudioTrack {
        if (!isCallAudioPrepared()) {
            prepareCallAudio()
        }
        synchronized(playLock) {
            if (closed.get()) throw IllegalStateException("audio bridge closed")
            audioTrack?.let { return it }
            val minBuf = AudioTrack.getMinBufferSize(
                OpusAudioCodec.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(OpusAudioCodec.FRAME_BYTES * 12)

            val track = AudioTrack.Builder()
                .setAudioAttributes(VOICE_ATTRIBUTES)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OpusAudioCodec.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.play()
            playing.set(true)
            audioTrack = track
            return track
        }
    }

    override fun readPCM(maxBytes: Long): ByteArray {
        if (closed.get()) throw EOFException("audio bridge closed")
        val target = maxBytes.coerceIn(2L, (OpusAudioCodec.FRAME_BYTES * 8).toLong()).toInt()
        val buf = ByteArray(target)
        val rec = try {
            ensureRecorder()
        } catch (e: IllegalStateException) {
            if (closed.get()) throw EOFException("audio bridge closed")
            throw e
        }
        var offset = 0
        while (offset < buf.size) {
            if (closed.get() || !capturing.get()) {
                throw EOFException("capture stopped")
            }
            val n = try {
                rec.read(buf, offset, buf.size - offset)
            } catch (e: IllegalStateException) {
                throw EOFException("capture stopped").apply { initCause(e) }
            }
            if (n <= 0) {
                throw EOFException("capture stopped ($n)")
            }
            offset += n
        }
        return buf
    }

    override fun stopCapture() {
        capturing.set(false)
        synchronized(recordLock) {
            runCatching { echoCanceler?.release() }
            runCatching { noiseSuppressor?.release() }
            runCatching {
                audioRecord?.stop()
                audioRecord?.release()
            }
            echoCanceler = null
            noiseSuppressor = null
            audioRecord = null
        }
    }

    override fun writePCM(pcm: ByteArray) {
        if (closed.get() || pcm.isEmpty()) return
        val track = try {
            ensurePlayer()
        } catch (e: IllegalStateException) {
            if (closed.get()) return
            throw e
        }
        var offset = 0
        while (offset < pcm.size) {
            if (closed.get() || !playing.get()) return
            val n = try {
                track.write(pcm, offset, pcm.size - offset)
            } catch (e: IllegalStateException) {
                if (closed.get() || !playing.get()) return
                throw e
            }
            if (n < 0) {
                if (closed.get() || !playing.get()) return
                throw IllegalStateException("AudioTrack.write failed: $n")
            }
            if (n == 0 && (closed.get() || !playing.get())) {
                return
            }
            offset += n
        }
    }

    override fun flushPlayback() {
        synchronized(playLock) {
            audioTrack?.let { track ->
                runCatching {
                    track.pause()
                    track.flush()
                    if (playing.get() && !closed.get()) {
                        track.play()
                    }
                }
            }
        }
    }

    override fun stopPlayback() {
        playing.set(false)
        synchronized(playLock) {
            runCatching {
                audioTrack?.pause()
                audioTrack?.flush()
                audioTrack?.stop()
                audioTrack?.release()
            }
            audioTrack = null
        }
    }

    override fun encodeOpus(pcm: ByteArray): ByteArray = codec.encode(pcm)

    override fun decodeOpus(opus: ByteArray): ByteArray = codec.decode(opus)

    fun close() {
        closed.set(true)
        stopCallAudio()
    }
}
