package com.spw.fm

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sqrt

internal interface AcousticStreamExtractor {
    fun isAvailable(): Boolean
    fun extract(filePath: String, shouldCancel: () -> Boolean): AcousticVector?
}

/**
 * 固定内存预算的流式声学特征分析器（纯 JVM，零宿主依赖）。
 * - 20ms（50 Hz）分帧，内置 250 Hz 一阶 IIR 低/高频分带，支持多窗口 seek 边界隔离（[beginSegment]）。
 * - 能量采用活动帧对数 dBFS；明暗度通过差分/过零频率映射消除采样率差异；动态范围融合 LRA(P90-P10) 与峰值因数。
 * - 节拍采用多频带对数通量 + 局部均值扣除 + 分段自相关 + 谐波增强 + 抛物线亚帧插值。
 */
internal class StreamingAcousticAnalyzer(
    private val sampleRate: Int,
    private val channels: Int
) {
    init {
        require(sampleRate > 0) { "sampleRate must be positive" }
        require(channels > 0) { "channels must be positive" }
    }

    private val frameSamples = (sampleRate / FRAMES_PER_SEC).coerceAtLeast(1)
    private val frameDurationSec = frameSamples.toDouble() / sampleRate.toDouble()
    private val lpAlpha = (1.0 - exp(-2.0 * PI * CROSSOVER_HZ / sampleRate)).coerceIn(0.0, 1.0)

    private val frameRms = FloatArray(MAX_FRAMES)
    private val lowRms = FloatArray(MAX_FRAMES)
    private val highRms = FloatArray(MAX_FRAMES)
    private val segmentIds = ByteArray(MAX_FRAMES)

    private var currentSegmentId: Int = 0
    private var frameCount = 0
    private var samplesInFrame = 0
    private var frameFullSumSq = 0.0
    private var frameLowSumSq = 0.0
    private var frameHighSumSq = 0.0

    private var sampleCount = 0L
    private var sumSq = 0.0
    private var diffSqSum = 0.0
    private var zeroCrossings = 0L
    private var peakAbs = 0.0
    private var prevSample = 0.0
    private var hasPrev = false
    private var lpState = 0.0

    /** 在不连续的 seek 采样窗口之间调用，隔离滤波器与帧差分状态避免伪瞬态。 */
    fun beginSegment() {
        if (samplesInFrame >= frameSamples / 2 && frameCount < MAX_FRAMES) {
            commitCurrentFrame()
        }
        samplesInFrame = 0
        frameFullSumSq = 0.0
        frameLowSumSq = 0.0
        frameHighSumSq = 0.0
        hasPrev = false
        prevSample = 0.0
        lpState = 0.0
        currentSegmentId = (currentSegmentId + 1) and 0x7F
    }

    fun feed(interleavedFloatPcm: FloatArray, floatCount: Int) {
        val usable = floatCount.coerceAtMost(interleavedFloatPcm.size)
        val frameStride = channels
        var i = 0
        while (i + frameStride <= usable) {
            var mono = 0.0
            for (c in 0 until frameStride) {
                val s = interleavedFloatPcm[i + c].toDouble()
                if (s.isFinite()) {
                    mono += s
                }
            }
            mono = (mono / frameStride).coerceIn(-1.0, 1.0)

            val absVal = if (mono < 0.0) -mono else mono
            if (absVal > peakAbs) peakAbs = absVal

            val sq = mono * mono
            sumSq += sq
            frameFullSumSq += sq

            lpState += lpAlpha * (mono - lpState)
            val hp = mono - lpState
            frameLowSumSq += lpState * lpState
            frameHighSumSq += hp * hp

            if (hasPrev) {
                val diff = mono - prevSample
                diffSqSum += diff * diff
                if ((mono >= 0.0 && prevSample < 0.0) || (mono < 0.0 && prevSample >= 0.0)) {
                    zeroCrossings++
                }
            } else {
                hasPrev = true
            }
            prevSample = mono
            sampleCount++
            samplesInFrame++

            if (samplesInFrame >= frameSamples) {
                if (frameCount < MAX_FRAMES) {
                    commitCurrentFrame()
                }
                samplesInFrame = 0
                frameFullSumSq = 0.0
                frameLowSumSq = 0.0
                frameHighSumSq = 0.0
            }

            i += frameStride
        }
    }

    fun finish(): AcousticVector? {
        if (samplesInFrame >= frameSamples / 2 && frameCount < MAX_FRAMES) {
            commitCurrentFrame()
            samplesInFrame = 0
        }

        val minSamples = (sampleRate / 2).toLong()
        if (sampleCount < minSamples || sampleCount <= 0L) return null

        val meanSq = sumSq / sampleCount.toDouble()
        if (!meanSq.isFinite() || meanSq <= SILENCE_MEAN_SQ) return null

        val activeRms = computeActiveRms(fallbackRms = sqrt(meanSq))
        val dbfs = 20.0 * log10(activeRms.coerceAtLeast(1e-6))
        val energy = ((dbfs + 36.0) / 32.0).coerceIn(0.0, 1.0).toFloat()

        val diffNorm = sqrt((diffSqSum / (4.0 * sumSq)).coerceIn(0.0, 1.0))
        val diffFreqHz = (asin(diffNorm) / PI) * sampleRate
        val zcrFreqHz = (zeroCrossings.toDouble() / sampleCount.toDouble()) * (sampleRate * 0.5)
        val brightness = (logFreqNorm(diffFreqHz) * 0.70 + logFreqNorm(zcrFreqHz) * 0.30)
            .coerceIn(0.0, 1.0)
            .toFloat()

        val lraNorm = computeLraNorm()
        val crestDb = 20.0 * log10((peakAbs / activeRms).coerceAtLeast(1.0))
        val crestNorm = ((crestDb - 3.0) / 18.0).coerceIn(0.0, 1.0)
        val dynamicRange = (lraNorm * 0.60 + crestNorm * 0.40).coerceIn(0.0, 1.0).toFloat()

        val bpm = estimateBpm().coerceIn(MIN_BPM, MAX_BPM)

        if (!bpm.isFinite() || !energy.isFinite() || !brightness.isFinite() || !dynamicRange.isFinite()) {
            return null
        }
        return AcousticVector(
            bpm = bpm,
            energy = energy,
            brightness = brightness,
            dynamicRange = dynamicRange
        )
    }

    private fun commitCurrentFrame() {
        val inv = 1.0 / samplesInFrame.toDouble()
        frameRms[frameCount] = sqrt(frameFullSumSq * inv).toFloat()
        lowRms[frameCount] = sqrt(frameLowSumSq * inv).toFloat()
        highRms[frameCount] = sqrt(frameHighSumSq * inv).toFloat()
        segmentIds[frameCount] = currentSegmentId.toByte()
        frameCount++
    }

    private fun computeActiveRms(fallbackRms: Double): Double {
        var sqSum = 0.0
        var activeCount = 0
        for (i in 0 until frameCount) {
            val rms = frameRms[i]
            if (rms >= ACTIVE_FRAME_RMS) {
                sqSum += rms.toDouble() * rms.toDouble()
                activeCount++
            }
        }
        return if (activeCount >= 5) sqrt(sqSum / activeCount) else fallbackRms
    }

    private fun computeLraNorm(): Double {
        var activeCount = 0
        for (i in 0 until frameCount) {
            if (frameRms[i] >= ACTIVE_FRAME_RMS) activeCount++
        }
        if (activeCount < 8) return 0.0
        val dbValues = DoubleArray(activeCount)
        var idx = 0
        for (i in 0 until frameCount) {
            val rms = frameRms[i]
            if (rms >= ACTIVE_FRAME_RMS) {
                dbValues[idx++] = 20.0 * log10(rms.toDouble())
            }
        }
        dbValues.sort()
        val p10 = dbValues[((activeCount - 1) * 0.10).toInt()]
        val p90 = dbValues[((activeCount - 1) * 0.90).toInt()]
        return ((p90 - p10) / 20.0).coerceIn(0.0, 1.0)
    }

    private fun logFreqNorm(hz: Double): Double {
        val clamped = hz.coerceIn(BRIGHTNESS_MIN_HZ, BRIGHTNESS_MAX_HZ)
        return (ln(clamped / BRIGHTNESS_MIN_HZ) / LOG_FREQ_SPAN).coerceIn(0.0, 1.0)
    }

    private fun estimateBpm(): Float {
        if (frameCount < 60) return DEFAULT_BPM

        val rawFlux = FloatArray(frameCount)
        var prevLowLog = ln(1.0 + 12.0 * lowRms[0])
        var prevHighLog = ln(1.0 + 12.0 * highRms[0])
        var maxFlux = 0f

        for (i in 1 until frameCount) {
            val lowLog = ln(1.0 + 12.0 * lowRms[i])
            val highLog = ln(1.0 + 12.0 * highRms[i])
            if (segmentIds[i] == segmentIds[i - 1]) {
                val dl = (lowLog - prevLowLog).coerceAtLeast(0.0)
                val dh = (highLog - prevHighLog).coerceAtLeast(0.0)
                val flux = (0.60 * dl + 0.40 * dh).toFloat()
                rawFlux[i] = flux
                if (flux > maxFlux) maxFlux = flux
            }
            prevLowLog = lowLog
            prevHighLog = highLog
        }
        if (maxFlux <= 1e-4f) return DEFAULT_BPM

        // 局部 11 帧均值扣除并半波整流（严格同分段），突出瞬态起音峰
        val onset = FloatArray(frameCount)
        var maxOnset = 0f
        var onsetEnergy = 0.0
        for (i in 1 until frameCount) {
            val seg = segmentIds[i]
            val left = (i - 5).coerceAtLeast(0)
            val right = (i + 5).coerceAtMost(frameCount - 1)
            var sum = 0.0
            var cnt = 0
            for (j in left..right) {
                if (segmentIds[j] == seg) {
                    sum += rawFlux[j]
                    cnt++
                }
            }
            val mean = if (cnt > 0) (sum / cnt).toFloat() else 0f
            val valRect = (rawFlux[i] - mean).coerceAtLeast(0f)
            onset[i] = valRect
            if (valRect > maxOnset) maxOnset = valRect
        }
        if (maxOnset <= 1e-5f) return DEFAULT_BPM

        for (i in 1 until frameCount) {
            val v = onset[i] / maxOnset
            onset[i] = v
            onsetEnergy += v * v
        }
        if (onsetEnergy <= 0.15) return DEFAULT_BPM

        val minLag = (60.0 / (MAX_BPM * frameDurationSec)).toInt().coerceAtLeast(4)
        val maxLag = (60.0 / (MIN_BPM * frameDurationSec)).toInt().coerceAtMost(frameCount - 4)
        if (minLag >= maxLag) return DEFAULT_BPM

        val maxCorrLag = (maxLag * 2).coerceAtMost(frameCount - 4)
        val corrArr = DoubleArray(maxCorrLag + 1)
        for (lag in minLag..maxCorrLag) {
            var corr = 0.0
            var pairs = 0
            for (i in 0 until frameCount - lag) {
                if (segmentIds[i] == segmentIds[i + lag]) {
                    corr += onset[i] * onset[i + lag]
                    pairs++
                }
            }
            if (pairs >= 20) {
                corrArr[lag] = corr / pairs.toDouble()
            }
        }

        var bestLag = -1
        var bestScore = -1.0
        for (lag in minLag..maxLag) {
            val r = corrArr[lag]
            if (r <= 0.0) continue
            val harmonic = if (lag * 2 <= maxCorrLag) 0.30 * minOf(r, corrArr[lag * 2]) else 0.0
            val subBeatPenalty = if (lag * 2 <= maxLag && corrArr[lag * 2] > r * 1.06) 0.72 else 1.0
            val candidateBpm = 60.0 / (lag * frameDurationSec)
            val logDist = ln(candidateBpm / 110.0) / 0.55
            val prior = exp(-0.5 * logDist * logDist)
            val score = (r + harmonic) * prior * subBeatPenalty
            if (score > bestScore) {
                bestScore = score
                bestLag = lag
            }
        }

        if (bestLag <= 0 || bestScore <= 1e-4) return DEFAULT_BPM

        var refinedLag = bestLag.toDouble()
        if (bestLag in (minLag + 1) until maxLag) {
            val y1 = corrArr[bestLag - 1]
            val y2 = corrArr[bestLag]
            val y3 = corrArr[bestLag + 1]
            val denom = y1 - 2.0 * y2 + y3
            if (denom < -1e-9 || denom > 1e-9) {
                val shift = (0.5 * (y1 - y3) / denom).coerceIn(-0.5, 0.5)
                refinedLag += shift
            }
        }
        return (60.0 / (refinedLag * frameDurationSec)).toFloat()
    }

    companion object {
        const val FRAMES_PER_SEC = 50
        const val MAX_FRAMES = 1600
        const val MIN_BPM = 60f
        const val MAX_BPM = 190f
        const val DEFAULT_BPM = 105f
        private const val CROSSOVER_HZ = 250.0
        private const val ACTIVE_FRAME_RMS = 0.003f
        private const val BRIGHTNESS_MIN_HZ = 200.0
        private const val BRIGHTNESS_MAX_HZ = 8000.0
        private val LOG_FREQ_SPAN = ln(BRIGHTNESS_MAX_HZ / BRIGHTNESS_MIN_HZ)
        private const val SILENCE_MEAN_SQ = 1e-7
    }
}
