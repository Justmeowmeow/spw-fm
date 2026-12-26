package com.spw.fm

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AcousticFeaturesTest {
    private val sampleRate = 44_100

    @Test
    fun `short or silent audio returns null`() {
        val shortAnalyzer = StreamingAcousticAnalyzer(sampleRate, 2)
        shortAnalyzer.feed(FloatArray(sampleRate / 2), sampleRate / 2) // 0.25s stereo
        assertNull(shortAnalyzer.finish())

        val silentAnalyzer = StreamingAcousticAnalyzer(sampleRate, 2)
        val zeros = FloatArray(4096)
        repeat(25) { silentAnalyzer.feed(zeros, zeros.size) }
        assertNull(silentAnalyzer.finish())
    }

    @Test
    fun `loud sine has significantly higher perceptual energy than quiet sine`() {
        val quiet = analyzeMono(sine(220.0, 2.0, 0.08f))
        val loud = analyzeMono(sine(220.0, 2.0, 0.65f))
        assertNotNull(quiet)
        assertNotNull(loud)
        assertTrue(loud.energy > quiet.energy + 0.35f, "loud=${loud.energy} quiet=${quiet.energy}")
        assertAllFinite(quiet)
        assertAllFinite(loud)
    }

    @Test
    fun `6kHz tone is brighter than 200Hz tone`() {
        val low = analyzeMono(sine(200.0, 2.0, 0.4f))
        val high = analyzeMono(sine(6000.0, 2.0, 0.4f))
        assertNotNull(low)
        assertNotNull(high)
        assertTrue(high.brightness > low.brightness + 0.6f, "high=${high.brightness} low=${low.brightness}")
        assertAllFinite(low)
        assertAllFinite(high)
    }

    @Test
    fun `percussive click train has higher dynamic range than steady sine`() {
        val steady = analyzeMono(sine(440.0, 4.0, 0.4f))
        val clicks = analyzeMono(clickTrain(120.0, 4.0))
        assertNotNull(steady)
        assertNotNull(clicks)
        assertTrue(clicks.dynamicRange > steady.dynamicRange + 0.3f, "clicks=${clicks.dynamicRange} steady=${steady.dynamicRange}")
        assertAllFinite(steady)
        assertAllFinite(clicks)
    }

    @Test
    fun `80 120 and 150 BPM click trains estimate accurately`() {
        for (target in listOf(80.0, 120.0, 150.0)) {
            val vec = analyzeMono(clickTrain(target, 10.0))
            assertNotNull(vec)
            assertAllFinite(vec)
            assertTrue(
                abs(vec.bpm - target.toFloat()) <= 6f,
                "Expected BPM near $target, got ${vec.bpm}"
            )
        }
    }

    @Test
    fun `72 BPM ballad with softer 8th-note hi-hats does not octave-double to 144 BPM`() {
        val seconds = 12.0
        val n = (sampleRate * seconds).toInt()
        val samples = FloatArray(n)
        val kickPeriod = (sampleRate * 60.0 / 72.0).toInt()
        val hatPeriod = (sampleRate * 60.0 / 144.0).toInt()
        val kickOmega = 2.0 * PI * 90.0 / sampleRate
        val hatOmega = 2.0 * PI * 5200.0 / sampleRate
        for (i in 0 until n) {
            val posKick = i % kickPeriod
            val posHat = i % hatPeriod
            val kick = sin(kickOmega * posKick) * exp(-posKick.toDouble() / (sampleRate * 0.045)) * 0.9
            val hat = sin(hatOmega * posHat) * exp(-posHat.toDouble() / (sampleRate * 0.012)) * 0.35
            samples[i] = (kick + hat).coerceIn(-1.0, 1.0).toFloat()
        }
        val vec = assertNotNull(analyzeMono(samples))
        assertAllFinite(vec)
        assertTrue(
            abs(vec.bpm - 72f) <= 6f,
            "Expected slow ballad BPM near 72 without octave doubling, got ${vec.bpm}"
        )
    }

    @Test
    fun `3-segment spliced audio with phase shifts still estimates 120 BPM`() {
        val analyzer = StreamingAcousticAnalyzer(sampleRate, 1)
        val seg1 = clickTrain(120.0, 8.0, phaseOffsetSec = 0.0)
        val seg2 = clickTrain(120.0, 8.0, phaseOffsetSec = 0.17)
        val seg3 = clickTrain(120.0, 8.0, phaseOffsetSec = 0.31)
        feedChunked(analyzer, seg1)
        analyzer.beginSegment()
        feedChunked(analyzer, seg2)
        analyzer.beginSegment()
        feedChunked(analyzer, seg3)
        val vec = assertNotNull(analyzer.finish())
        assertAllFinite(vec)
        assertTrue(abs(vec.bpm - 120f) <= 6f, "Expected spliced BPM near 120, got ${vec.bpm}")
    }

    @Test
    fun `brightness is sample-rate invariant between 44_1kHz and 96kHz`() {
        val vec44 = assertNotNull(analyzeMono(sine(2000.0, 2.0, 0.4f, sr = 44_100), sr = 44_100))
        val vec96 = assertNotNull(analyzeMono(sine(2000.0, 2.0, 0.4f, sr = 96_000), sr = 96_000))
        assertAllFinite(vec44)
        assertAllFinite(vec96)
        assertTrue(
            abs(vec44.brightness - vec96.brightness) <= 0.03f,
            "44.1k=${vec44.brightness} 96k=${vec96.brightness}"
        )
    }

    @Test
    fun `leading silence does not distort active energy or dynamic range`() {
        val pure = assertNotNull(analyzeMono(sine(440.0, 3.0, 0.5f)))
        val withIntro = FloatArray(sampleRate * 2) + sine(440.0, 3.0, 0.5f)
        val introVec = assertNotNull(analyzeMono(withIntro))
        assertAllFinite(introVec)
        assertTrue(abs(introVec.energy - pure.energy) <= 0.05f, "pure=${pure.energy} withIntro=${introVec.energy}")
        assertTrue(
            abs(introVec.dynamicRange - pure.dynamicRange) <= 0.1f,
            "pure=${pure.dynamicRange} withIntro=${introVec.dynamicRange}"
        )
    }

    private fun analyzeMono(samples: FloatArray, sr: Int = sampleRate): AcousticVector? {
        val analyzer = StreamingAcousticAnalyzer(sr, 1)
        feedChunked(analyzer, samples)
        return analyzer.finish()
    }

    private fun feedChunked(analyzer: StreamingAcousticAnalyzer, samples: FloatArray) {
        val buf = FloatArray(1024)
        var offset = 0
        while (offset < samples.size) {
            val count = minOf(buf.size, samples.size - offset)
            samples.copyInto(buf, 0, offset, offset + count)
            analyzer.feed(buf, count)
            offset += count
        }
    }

    private fun sine(freqHz: Double, seconds: Double, amplitude: Float, sr: Int = sampleRate): FloatArray {
        val n = (sr * seconds).toInt()
        val out = FloatArray(n)
        val omega = 2.0 * PI * freqHz / sr
        for (i in 0 until n) {
            out[i] = (sin(omega * i) * amplitude).toFloat()
        }
        return out
    }

    private fun clickTrain(bpm: Double, seconds: Double, phaseOffsetSec: Double = 0.0): FloatArray {
        val n = (sampleRate * seconds).toInt()
        val out = FloatArray(n)
        val periodSamples = (sampleRate * 60.0 / bpm).toInt()
        val phaseSamples = (sampleRate * phaseOffsetSec).toInt()
        val omega = 2.0 * PI * 180.0 / sampleRate
        var i = 0
        while (i < n) {
            val posInBeat = (i + phaseSamples) % periodSamples
            val env = exp(-posInBeat.toDouble() / (sampleRate * 0.025))
            out[i] = (sin(omega * posInBeat) * env * 0.9).toFloat()
            i++
        }
        return out
    }

    private fun assertAllFinite(v: AcousticVector) {
        assertTrue(v.bpm.isFinite() && v.bpm in 60f..190f)
        assertTrue(v.energy.isFinite() && v.energy in 0f..1f)
        assertTrue(v.brightness.isFinite() && v.brightness in 0f..1f)
        assertTrue(v.dynamicRange.isFinite() && v.dynamicRange in 0f..1f)
    }
}
