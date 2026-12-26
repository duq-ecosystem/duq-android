package ai.duq.node

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder

class OpusAudioCodec {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 1
        const val FRAME_SAMPLES = 320 // 20 ms at 16 kHz
        const val FRAME_BYTES = FRAME_SAMPLES * 2
        const val BITRATE = 24_000
        const val MAX_PACKET_BYTES = 1500
    }

    private val encoderLock = Any()
    private val decoderLock = Any()

    private val encoder = OpusEncoder(SAMPLE_RATE, CHANNELS, OpusApplication.OPUS_APPLICATION_VOIP).apply {
        bitrate = BITRATE
    }
    private val decoder = OpusDecoder(SAMPLE_RATE, CHANNELS)

    fun encode(pcm: ByteArray): ByteArray {
        require(pcm.size == FRAME_BYTES) { "expected $FRAME_BYTES PCM bytes, got ${pcm.size}" }
        val shorts = ShortArray(FRAME_SAMPLES)
        for (i in 0 until FRAME_SAMPLES) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt() shl 8
            shorts[i] = (hi or lo).toShort()
        }
        val out = ByteArray(MAX_PACKET_BYTES)
        val encodedLen = synchronized(encoderLock) {
            encoder.encode(shorts, 0, FRAME_SAMPLES, out, 0, out.size)
        }
        return out.copyOf(encodedLen)
    }

    fun decode(opus: ByteArray): ByteArray {
        val shorts = ShortArray(FRAME_SAMPLES)
        val decodedSamples = synchronized(decoderLock) {
            decoder.decode(opus, 0, opus.size, shorts, 0, FRAME_SAMPLES, false)
        }
        val out = ByteArray(decodedSamples * 2)
        for (i in 0 until decodedSamples) {
            val v = shorts[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }
}
