package ai.duq.node

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
    private val encodeShorts = ShortArray(FRAME_SAMPLES)
    private val encodeOutBuf = ByteArray(MAX_PACKET_BYTES)

    private val decoder = OpusDecoder(SAMPLE_RATE, CHANNELS)
    private val decodeShorts = ShortArray(FRAME_SAMPLES)

    fun encode(pcm: ByteArray): ByteArray {
        require(pcm.size == FRAME_BYTES) { "expected $FRAME_BYTES PCM bytes, got ${pcm.size}" }
        return synchronized(encoderLock) {
            ByteBuffer.wrap(pcm)
                .order(ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer()
                .get(encodeShorts, 0, FRAME_SAMPLES)
            val encodedLen = encoder.encode(
                encodeShorts,
                0,
                FRAME_SAMPLES,
                encodeOutBuf,
                0,
                encodeOutBuf.size,
            )
            encodeOutBuf.copyOf(encodedLen)
        }
    }

    fun decode(opus: ByteArray): ByteArray {
        return synchronized(decoderLock) {
            val decodedSamples = decoder.decode(
                opus,
                0,
                opus.size,
                decodeShorts,
                0,
                FRAME_SAMPLES,
                false,
            )
            val out = ByteArray(decodedSamples * 2)
            ByteBuffer.wrap(out)
                .order(ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer()
                .put(decodeShorts, 0, decodedSamples)
            out
        }
    }
}
