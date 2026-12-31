package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*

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
        assertTrue(clicks.pulseClarity > steady.pulseClarity + 0.5f, "clicksPc=${clicks.pulseClarity} steadyPc=${steady.pulseClarity}")
        assertTrue(clicks.percussiveness > steady.percussiveness + 0.4f, "clicksPr=${clicks.percussiveness} steadyPr=${steady.percussiveness}")
        assertAllFinite(steady)
        assertAllFinite(clicks)
    }

    @Test
    fun `percussiveness is loudness invariant between quiet and loud click trains`() {
        val quietRaw = clickTrain(120.0, 6.0)
        val loudRaw = quietRaw.copyOf()
        for (i in quietRaw.indices) quietRaw[i] = quietRaw[i] * 0.25f
        val quiet = assertNotNull(analyzeMono(quietRaw))
        val loud = assertNotNull(analyzeMono(loudRaw))
        assertAllFinite(quiet)
        assertAllFinite(loud)
        assertTrue(
            abs(quiet.percussiveness - loud.percussiveness) <= 0.15f,
            "quietPr=${quiet.percussiveness} loudPr=${loud.percussiveness}"
        )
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
            abs(vec44.brightness - vec96.brightness) <= 0.04f,
            "44.1k=${vec44.brightness} 96k=${vec96.brightness}"
        )
        assertTrue(
            abs(vec44.roughness - vec96.roughness) <= 0.05f,
            "rough44=${vec44.roughness} rough96=${vec96.roughness}"
        )

        val click44 = assertNotNull(analyzeMono(clickTrain(120.0, 8.0, sr = 44_100), sr = 44_100))
        val click96 = assertNotNull(analyzeMono(clickTrain(120.0, 8.0, sr = 96_000), sr = 96_000))
        assertAllFinite(click44)
        assertAllFinite(click96)
        assertTrue(abs(click44.bpm - click96.bpm) <= 6f, "bpm44=${click44.bpm} bpm96=${click96.bpm}")
        assertTrue(abs(click44.percussiveness - click96.percussiveness) <= 0.12f, "pr44=${click44.percussiveness} pr96=${click96.percussiveness}")
        assertTrue(abs(click44.pulseClarity - click96.pulseClarity) <= 0.18f, "pc44=${click44.pulseClarity} pc96=${click96.pulseClarity}")
    }

    @Test
    fun `noisy signal has significantly higher roughness than pure tonal chord`() {
        val n = sampleRate * 3
        val chord = FloatArray(n) { i ->
            val t = i.toDouble() / sampleRate
            ((sin(2.0 * PI * 261.63 * t) + sin(2.0 * PI * 329.63 * t) + sin(2.0 * PI * 392.0 * t)) * 0.18).toFloat()
        }
        val rng = kotlin.random.Random(7)
        val noise = FloatArray(n) { ((rng.nextDouble() * 2.0 - 1.0) * 0.35).toFloat() }
        val chordVec = assertNotNull(analyzeMono(chord))
        val noiseVec = assertNotNull(analyzeMono(noise))
        assertAllFinite(chordVec)
        assertAllFinite(noiseVec)
        assertTrue(
            noiseVec.roughness > chordVec.roughness + 0.40f,
            "noiseRg=${noiseVec.roughness} chordRg=${chordVec.roughness}"
        )
    }

    @Test
    fun `vocal-band steady tone plus kick and hi-hat still preserves percussiveness and pulseClarity`() {
        val seconds = 8.0
        val n = (sampleRate * seconds).toInt()
        val pureVocal = FloatArray(n)
        val mixed = FloatArray(n)
        val beatPeriod = (sampleRate * 60.0 / 120.0).toInt()
        val vocalOmega = 2.0 * PI * 600.0 / sampleRate
        val kickOmega = 2.0 * PI * 90.0 / sampleRate
        val hatOmega = 2.0 * PI * 5000.0 / sampleRate
        for (i in 0 until n) {
            val v = sin(vocalOmega * i) * 0.32
            pureVocal[i] = v.toFloat()
            val pos = i % beatPeriod
            val kick = sin(kickOmega * pos) * exp(-pos.toDouble() / (sampleRate * 0.035)) * 0.55
            val hatPos = (i + beatPeriod / 2) % beatPeriod
            val hat = sin(hatOmega * hatPos) * exp(-hatPos.toDouble() / (sampleRate * 0.012)) * 0.25
            mixed[i] = (v + kick + hat).coerceIn(-1.0, 1.0).toFloat()
        }
        val vocalVec = assertNotNull(analyzeMono(pureVocal))
        val mixedVec = assertNotNull(analyzeMono(mixed))
        assertAllFinite(vocalVec)
        assertAllFinite(mixedVec)
        assertTrue(mixedVec.percussiveness > vocalVec.percussiveness + 0.03f, "mixPr=${mixedVec.percussiveness} vocPr=${vocalVec.percussiveness}")
        assertTrue(mixedVec.percussiveness < 0.92f, "mixPr should not clip near 1.0, got ${mixedVec.percussiveness}")
        assertTrue(mixedVec.pulseClarity > vocalVec.pulseClarity + 0.30f, "mixPc=${mixedVec.pulseClarity} vocPc=${vocalVec.pulseClarity}")
        assertTrue(abs(mixedVec.bpm - 120f) <= 6f, "mixBpm=${mixedVec.bpm}")
    }

    @Test
    fun `polyphonic vocal plus noise and drums does not saturate percussiveness to 1_0`() {
        val seconds = 8.0
        val n = (sampleRate * seconds).toInt()
        val samples = FloatArray(n)
        val beatPeriod = (sampleRate * 60.0 / 118.0).toInt()
        val rng = kotlin.random.Random(13)
        for (i in 0 until n) {
            val t = i.toDouble() / sampleRate
            val vocal = (sin(2.0 * PI * 440.0 * t) + 0.6 * sin(2.0 * PI * 880.0 * t) + 0.3 * sin(2.0 * PI * 1320.0 * t)) * 0.16
            val pos = i % beatPeriod
            val kick = sin(2.0 * PI * 85.0 * pos / sampleRate) * exp(-pos.toDouble() / (sampleRate * 0.04)) * 0.55
            val hatPos = (i + beatPeriod / 2) % beatPeriod
            val hat = (rng.nextDouble() * 2.0 - 1.0) * exp(-hatPos.toDouble() / (sampleRate * 0.018)) * 0.30
            val bed = (rng.nextDouble() * 2.0 - 1.0) * 0.08
            samples[i] = (vocal + kick + hat + bed).coerceIn(-1.0, 1.0).toFloat()
        }
        val vec = assertNotNull(analyzeMono(samples))
        assertAllFinite(vec)
        assertTrue(vec.percussiveness in 0.25f..0.90f, "Expected unsaturated polyphonic percussiveness, got ${vec.percussiveness}")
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

    @Test
    fun `band ratios distinguish bass from treble and timbre MFCC is loudness invariant`() {
        val bass = assertNotNull(analyzeMono(sine(120.0, 2.0, 0.4f)))
        val treble = assertNotNull(analyzeMono(sine(4500.0, 2.0, 0.4f)))
        assertAllFinite(bass)
        assertAllFinite(treble)
        assertTrue(bass.lowBandRatio > treble.lowBandRatio + 0.5f, "bassLow=${bass.lowBandRatio} trebleLow=${treble.lowBandRatio}")
        assertTrue(treble.highBandRatio > bass.highBandRatio + 0.5f, "trebleHigh=${treble.highBandRatio} bassHigh=${bass.highBandRatio}")
        assertTrue(bass.hasTimbre())
        assertTrue(treble.hasTimbre())

        // Loudness invariance of timbre1..6
        val quietBass = assertNotNull(analyzeMono(sine(120.0, 2.0, 0.12f)))
        assertTrue(abs(bass.timbre1 - quietBass.timbre1) <= 0.05f, "t1=${bass.timbre1} quietT1=${quietBass.timbre1}")
        assertTrue(abs(bass.timbre2 - quietBass.timbre2) <= 0.05f, "t2=${bass.timbre2} quietT2=${quietBass.timbre2}")
        assertTrue(abs(bass.timbre3 - quietBass.timbre3) <= 0.05f, "t3=${bass.timbre3} quietT3=${quietBass.timbre3}")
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

    private fun clickTrain(bpm: Double, seconds: Double, phaseOffsetSec: Double = 0.0, sr: Int = sampleRate): FloatArray {
        val n = (sr * seconds).toInt()
        val out = FloatArray(n)
        val periodSamples = (sr * 60.0 / bpm).toInt()
        val phaseSamples = (sr * phaseOffsetSec).toInt()
        val omega = 2.0 * PI * 180.0 / sr
        var i = 0
        while (i < n) {
            val posInBeat = (i + phaseSamples) % periodSamples
            val env = exp(-posInBeat.toDouble() / (sr * 0.025))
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
        assertTrue(v.pulseClarity.isFinite() && v.pulseClarity in 0f..1f)
        assertTrue(v.percussiveness.isFinite() && v.percussiveness in 0f..1f)
        assertTrue(v.roughness.isFinite() && v.roughness in 0f..1f)
        assertTrue(v.lowBandRatio.isFinite() && v.lowBandRatio in 0f..1f)
        assertTrue(v.highBandRatio.isFinite() && v.highBandRatio in 0f..1f)
        assertTrue(v.timbre1.isFinite() && v.timbre1 in -1f..1f)
        assertTrue(v.timbre2.isFinite() && v.timbre2 in -1f..1f)
        assertTrue(v.timbre3.isFinite() && v.timbre3 in -1f..1f)
        assertTrue(v.timbre4.isFinite() && v.timbre4 in -1f..1f)
        assertTrue(v.timbre5.isFinite() && v.timbre5 in -1f..1f)
        assertTrue(v.timbre6.isFinite() && v.timbre6 in -1f..1f)
    }
}
