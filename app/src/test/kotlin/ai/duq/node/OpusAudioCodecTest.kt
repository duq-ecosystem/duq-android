package ai.duq.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class OpusAudioCodecTest {
    @Test
    fun roundTrip20msPcmFramePreservesSignal() {
        val codec = OpusAudioCodec()
        val pcm = sineFrame(440.0, 12_000.0)

        val opus = codec.encode(pcm)
        assertTrue("encoded Opus packet should be non-empty", opus.isNotEmpty())
        assertTrue("encoded Opus packet should compress 640 PCM bytes", opus.size < pcm.size)

        val decoded = codec.decode(opus)
        assertEquals(OpusAudioCodec.FRAME_BYTES, decoded.size)
        assertTrue("decoded audio should contain non-silent waveform", peakAmplitude(decoded) > 1000)
    }

    @Test
    fun multiFrameAndConcurrentEncodeDecodeReusePreallocatedBuffersSafely() {
        val codec = OpusAudioCodec()
        val loud = sineFrame(520.0, 14_000.0)
        val silent = ByteArray(OpusAudioCodec.FRAME_BYTES)

        val pool = Executors.newFixedThreadPool(4)
        try {
            val futures = (1..24).map { idx ->
                pool.submit<Boolean> {
                    val src = if (idx % 2 == 0) loud else silent
                    val pkt = codec.encode(src)
                    val out = codec.decode(pkt)
                    pkt.isNotEmpty() && out.size == OpusAudioCodec.FRAME_BYTES
                }
            }
            for (f in futures) {
                assertTrue(f.get(5, TimeUnit.SECONDS))
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectWrongFrameSize() {
        OpusAudioCodec().encode(ByteArray(320))
    }

    private fun sineFrame(freqHz: Double, amplitude: Double): ByteArray {
        val pcm = ByteArray(OpusAudioCodec.FRAME_BYTES)
        for (i in 0 until OpusAudioCodec.FRAME_SAMPLES) {
            val sample = (sin(2.0 * PI * freqHz * i / OpusAudioCodec.SAMPLE_RATE) * amplitude).toInt().toShort()
            pcm[i * 2] = (sample.toInt() and 0xFF).toByte()
            pcm[i * 2 + 1] = ((sample.toInt() ushr 8) and 0xFF).toByte()
        }
        return pcm
    }

    private fun peakAmplitude(pcm: ByteArray): Int {
        var maxAmp = 0
        for (i in 0 until OpusAudioCodec.FRAME_SAMPLES) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt() shl 8
            val s = abs((hi or lo).toShort().toInt())
            if (s > maxAmp) maxAmp = s
        }
        return maxAmp
    }
}
