package ai.duq.node

import ai.duq.node.bridge.AudioBridge
import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import java.io.EOFException
import java.util.concurrent.atomic.AtomicBoolean

class AndroidAudioBridge : AudioBridge {
    private val codec = OpusAudioCodec()
    private val closed = AtomicBoolean(false)
    private val recordLock = Any()
    private val playLock = Any()

    private var audioRecord: AudioRecord? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null
    private var audioTrack: AudioTrack? = null

    @SuppressLint("MissingPermission")
    private fun ensureRecorder(): AudioRecord {
        synchronized(recordLock) {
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
            rec.startRecording()
            audioRecord = rec
            return rec
        }
    }

    private fun ensurePlayer(): AudioTrack {
        synchronized(playLock) {
            audioTrack?.let { return it }
            val minBuf = AudioTrack.getMinBufferSize(
                OpusAudioCodec.SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(OpusAudioCodec.FRAME_BYTES * 8)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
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
            audioTrack = track
            return track
        }
    }

    override fun readPCM(buf: ByteArray): Long {
        if (closed.get()) throw EOFException("audio bridge closed")
        val rec = ensureRecorder()
        var offset = 0
        while (offset < buf.size && !closed.get()) {
            val n = rec.read(buf, offset, buf.size - offset)
            if (n <= 0) {
                throw EOFException("capture stopped ($n)")
            }
            offset += n
        }
        if (closed.get() && offset == 0) {
            throw EOFException("audio bridge closed")
        }
        return offset.toLong()
    }

    override fun stopCapture() {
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
        val track = ensurePlayer()
        var offset = 0
        while (offset < pcm.size && !closed.get()) {
            val n = track.write(pcm, offset, pcm.size - offset)
            if (n < 0) {
                throw IllegalStateException("AudioTrack.write failed: $n")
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
                    track.play()
                }
            }
        }
    }

    override fun stopPlayback() {
        synchronized(playLock) {
            runCatching {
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
        stopCapture()
        stopPlayback()
    }
}
