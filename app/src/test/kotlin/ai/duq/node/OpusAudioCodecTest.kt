package ai.duq.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class OpusAudioCodecTest {
    @Test
    fun roundTrip20msPcmFramePreservesSignal() {
        val codec = OpusAudioCodec()
        val pcm = ByteArray(OpusAudioCodec.FRAME_BYTES)
        for (i in 0 until OpusAudioCodec.FRAME_SAMPLES) {
            val sample = (sin(2.0 * PI * 440.0 * i / OpusAudioCodec.SAMPLE_RATE) * 12_000.0).toInt().toShort()
            pcm[i * 2] = (sample.toInt() and 0xFF).toByte()
            pcm[i * 2 + 1] = ((sample.toInt() ushr 8) and 0xFF).toByte()
        }

        val opus = codec.encode(pcm)
        assertTrue("encoded Opus packet should be non-empty", opus.isNotEmpty())
        assertTrue("encoded Opus packet should compress 640 PCM bytes", opus.size < pcm.size)

        val decoded = codec.decode(opus)
        assertEquals(OpusAudioCodec.FRAME_BYTES, decoded.size)

        var maxAmp = 0
        for (i in 0 until OpusAudioCodec.FRAME_SAMPLES) {
            val lo = decoded[i * 2].toInt() and 0xFF
            val hi = decoded[i * 2 + 1].toInt() shl 8
            val s = abs((hi or lo).toShort().toInt())
            if (s > maxAmp) maxAmp = s
        }
        assertTrue("decoded audio should contain non-silent waveform (maxAmp=$maxAmp)", maxAmp > 1000)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectWrongFrameSize() {
        OpusAudioCodec().encode(ByteArray(320))
    }
}
