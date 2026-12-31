package com.spw.fm.acoustic

import com.spw.fm.engine.*
import com.spw.fm.store.*

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

internal interface AcousticStreamExtractor {
    fun isAvailable(): Boolean
    fun extract(filePath: String, shouldCancel: () -> Boolean): AcousticVector?
}

/**
 * 固定内存预算的流式声学特征分析器（纯 JVM，零宿主依赖，零逐帧堆分配）。
 * - 20ms（50 Hz）分帧 + 原地 Radix-2 512 点 Hann 窗 FFT，支持 Hi-Res 自动降采样（44.1/48/96/192 kHz 一致）。
 * - 能量采用活动帧对数 dBFS；明暗度融合频谱质心与 85% 滚降频率；粗糙度采用频谱平坦度（Spectral Flatness）。
 * - 打击感与节拍清晰度均来自绕开人声主频段的 FFT 分频带起音通量（40–220 Hz 底鼓 + 2–8 kHz 军鼓/镲片），
 *   不受母带响度差异和持续人声/和弦掩蔽。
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
    private val fftStride = (sampleRate / 48_000).coerceAtLeast(1)
    private val effSampleRate = sampleRate.toDouble() / fftStride.toDouble()
    private val binHz = effSampleRate / FFT_SIZE.toDouble()

    private val frameRms = FloatArray(MAX_FRAMES)
    private val frameBeatFlux = FloatArray(MAX_FRAMES)
    private val segmentIds = ByteArray(MAX_FRAMES)

    // 复用 FFT 工作缓冲，避免逐帧 GC 分配
    private val fftBuf = FloatArray(FFT_SIZE)
    private val fftRe = DoubleArray(FFT_SIZE)
    private val fftIm = DoubleArray(FFT_SIZE)
    private val prevLogMag = FloatArray(FFT_HALF + 1)

    private var currentSegmentId: Int = 0
    private var frameCount = 0
    private var samplesInFrame = 0
    private var frameFullSumSq = 0.0
    private var fftFill = 0
    private var stridePos = 0
    private var hasPrevSpectrum = false
    private var runningRms = 0.0

    private var sampleCount = 0L
    private var sumSq = 0.0
    private var peakAbs = 0.0

    private var centroidWeightedSum = 0.0
    private var rolloffWeightedSum = 0.0
    private var flatnessWeightedSum = 0.0
    private var lowRatioWeightedSum = 0.0
    private var highRatioWeightedSum = 0.0
    private var bandWeightSum = 0.0
    private val timbreWeightedSum = DoubleArray(TIMBRE_DIMS)
    private var timbreWeightSum = 0.0
    private var spectralWeightSum = 0.0

    // 预计算 16 带三角 Mel 滤波器组（100..min(8000, Nyquist) Hz）与当前帧功率缓冲
    private val melPowers = DoubleArray(MEL_BANDS)
    private val melBankStart = IntArray(MEL_BANDS)
    private val melBankEnd = IntArray(MEL_BANDS)
    private val melBankWeights: Array<FloatArray> = buildMelFilterBank(binHz, effSampleRate * 0.5)

    /** 在不连续的 seek 采样窗口之间调用，隔离频谱差分与帧边界避免伪瞬态。 */
    fun beginSegment() {
        if (samplesInFrame >= frameSamples / 2 && frameCount < MAX_FRAMES) {
            commitCurrentFrame()
        }
        samplesInFrame = 0
        frameFullSumSq = 0.0
        fftFill = 0
        stridePos = 0
        hasPrevSpectrum = false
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

            if (stridePos % fftStride == 0 && fftFill < FFT_SIZE) {
                fftBuf[fftFill++] = mono.toFloat()
            }
            stridePos++
            sampleCount++
            samplesInFrame++

            if (samplesInFrame >= frameSamples) {
                if (frameCount < MAX_FRAMES) {
                    commitCurrentFrame()
                }
                samplesInFrame = 0
                frameFullSumSq = 0.0
                fftFill = 0
                stridePos = 0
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

        val brightness: Float
        val roughness: Float
        if (spectralWeightSum > 1e-9) {
            val avgCentroidHz = centroidWeightedSum / spectralWeightSum
            val avgRolloffHz = rolloffWeightedSum / spectralWeightSum
            val avgFlatness = (flatnessWeightedSum / spectralWeightSum).coerceIn(0.0, 1.0)
            brightness = (logFreqNorm(avgCentroidHz) * 0.65 + logFreqNorm(avgRolloffHz) * 0.35)
                .coerceIn(0.0, 1.0)
                .toFloat()
            roughness = (ln(1.0 + 25.0 * avgFlatness) / LOG_FLATNESS_SPAN)
                .coerceIn(0.0, 1.0)
                .toFloat()
        } else {
            brightness = 0.5f
            roughness = 0.0f
        }

        val lraNorm = computeLraNorm()
        val crestDb = 20.0 * log10((peakAbs / activeRms).coerceAtLeast(1.0))
        val crestNorm = ((crestDb - 3.0) / 18.0).coerceIn(0.0, 1.0)
        val dynamicRange = (lraNorm * 0.60 + crestNorm * 0.40).coerceIn(0.0, 1.0).toFloat()

        val percussiveness = computePercussiveness(activeRms)
        val (rawBpm, pulseClarity) = estimateTempoAndClarity()
        val bpm = rawBpm.coerceIn(MIN_BPM, MAX_BPM)

        val lowBandRatio = if (bandWeightSum > 1e-9) {
            (lowRatioWeightedSum / bandWeightSum).coerceIn(0.0, 1.0).toFloat()
        } else 0.36f
        val highBandRatio = if (bandWeightSum > 1e-9) {
            (highRatioWeightedSum / bandWeightSum).coerceIn(0.0, 1.0).toFloat()
        } else 0.06f
        val t1: Float; val t2: Float; val t3: Float; val t4: Float; val t5: Float; val t6: Float
        if (timbreWeightSum > 1e-9) {
            val invT = 1.0 / timbreWeightSum
            t1 = (timbreWeightedSum[0] * invT).toFloat().coerceIn(-1f, 1f)
            t2 = (timbreWeightedSum[1] * invT).toFloat().coerceIn(-1f, 1f)
            t3 = (timbreWeightedSum[2] * invT).toFloat().coerceIn(-1f, 1f)
            t4 = (timbreWeightedSum[3] * invT).toFloat().coerceIn(-1f, 1f)
            t5 = (timbreWeightedSum[4] * invT).toFloat().coerceIn(-1f, 1f)
            t6 = (timbreWeightedSum[5] * invT).toFloat().coerceIn(-1f, 1f)
        } else {
            t1 = 0f; t2 = 0f; t3 = 0f; t4 = 0f; t5 = 0f; t6 = 0f
        }

        if (!bpm.isFinite() || !energy.isFinite() || !brightness.isFinite() ||
            !dynamicRange.isFinite() || !pulseClarity.isFinite() ||
            !percussiveness.isFinite() || !roughness.isFinite() ||
            !lowBandRatio.isFinite() || !highBandRatio.isFinite() ||
            !t1.isFinite() || !t2.isFinite() || !t3.isFinite() ||
            !t4.isFinite() || !t5.isFinite() || !t6.isFinite()
        ) {
            return null
        }
        return AcousticVector(
            bpm = bpm,
            energy = energy,
            brightness = brightness,
            dynamicRange = dynamicRange,
            pulseClarity = pulseClarity,
            percussiveness = percussiveness,
            roughness = roughness,
            lowBandRatio = lowBandRatio,
            highBandRatio = highBandRatio,
            timbre1 = t1,
            timbre2 = t2,
            timbre3 = t3,
            timbre4 = t4,
            timbre5 = t5,
            timbre6 = t6
        )
    }

    private fun commitCurrentFrame() {
        val inv = 1.0 / samplesInFrame.toDouble()
        val rmsVal = sqrt(frameFullSumSq * inv).toFloat()
        frameRms[frameCount] = rmsVal
        segmentIds[frameCount] = currentSegmentId.toByte()

        // 零填充 + Hann 窗
        for (i in 0 until FFT_SIZE) {
            fftRe[i] = if (i < fftFill) fftBuf[i].toDouble() * HANN_WINDOW[i] else 0.0
            fftIm[i] = 0.0
        }
        fftInPlace(fftRe, fftIm)

        runningRms = if (runningRms <= 0.0) rmsVal.toDouble() else runningRms * 0.95 + rmsVal * 0.05
        val scale = (runningRms * FFT_SIZE * 0.08).coerceAtLeast(1e-4)

        var magSum = 0.0
        var weightedFreqSum = 0.0
        var totalPow10k = 0.0
        var fullBandPow = 0.0
        var lowBandPow = 0.0
        var highBandPow = 0.0
        var sfLogSum = 0.0
        var sfPowSum = 0.0
        var sfCount = 0
        if (rmsVal >= ACTIVE_FRAME_RMS) {
            for (b in 0 until MEL_BANDS) melPowers[b] = 0.0
        }

        var kickSum = 0.0
        var kickCount = 0
        var highSum = 0.0
        var highCount = 0
        var fullSum = 0.0
        var fullCount = 0

        for (k in 1..FFT_HALF) {
            val freq = k * binHz
            val re = fftRe[k]
            val im = fftIm[k]
            val power = re * re + im * im
            val mag = sqrt(power)

            if (rmsVal >= ACTIVE_FRAME_RMS) {
                if (freq in 40.0..10_000.0) {
                    fullBandPow += power
                    if (freq <= 250.0) {
                        lowBandPow += power
                    } else if (freq >= 2_500.0) {
                        highBandPow += power
                    }
                }
                if (freq in 100.0..10_000.0) {
                    magSum += mag
                    weightedFreqSum += mag * freq
                    totalPow10k += power
                }
                if (freq in 250.0..8_000.0) {
                    val pSafe = power + 1e-12
                    sfLogSum += ln(pSafe)
                    sfPowSum += pSafe
                    sfCount++
                }
            }

            val logMag = ln(1.0 + 10.0 * (mag / scale)).toFloat()
            if (hasPrevSpectrum && freq in 40.0..8_000.0) {
                val diff = (logMag - prevLogMag[k]).coerceAtLeast(0f).toDouble()
                fullSum += diff
                fullCount++
                if (freq <= 220.0) {
                    kickSum += diff
                    kickCount++
                } else if (freq >= 2_000.0) {
                    highSum += diff
                    highCount++
                }
            }
            prevLogMag[k] = logMag
        }

        if (rmsVal >= ACTIVE_FRAME_RMS && magSum > 1e-9 && totalPow10k > 1e-12) {
            val centroidHz = weightedFreqSum / magSum
            val targetPow = totalPow10k * 0.85
            var cumPow = 0.0
            var rolloffHz = 10_000.0
            for (k in 1..FFT_HALF) {
                val freq = k * binHz
                if (freq < 100.0) continue
                if (freq > 10_000.0) break
                val re = fftRe[k]
                val im = fftIm[k]
                val p = re * re + im * im
                val nextCum = cumPow + p
                if (nextCum >= targetPow) {
                    val frac = if (p > 1e-18) ((targetPow - cumPow) / p).coerceIn(0.0, 1.0) else 0.0
                    rolloffHz = ((k - 1) + frac) * binHz
                    break
                }
                cumPow = nextCum
            }
            val w = rmsVal.toDouble()
            centroidWeightedSum += centroidHz * w
            rolloffWeightedSum += rolloffHz * w
            if (sfCount > 0) {
                val geoMean = exp(sfLogSum / sfCount)
                val arithMean = sfPowSum / sfCount
                val sf = (geoMean / arithMean).coerceIn(0.0, 1.0)
                flatnessWeightedSum += sf * w
            }
            spectralWeightSum += w
            if (fullBandPow > 1e-12) {
                lowRatioWeightedSum += (lowBandPow / fullBandPow).coerceIn(0.0, 1.0) * w
                highRatioWeightedSum += (highBandPow / fullBandPow).coerceIn(0.0, 1.0) * w
                bandWeightSum += w
            }
            // 计算响度无关的对数 Mel 频谱能量与 DCT-II 音色系数 c1..c6
            var totalMelPow = 0.0
            for (b in 0 until MEL_BANDS) {
                val startK = melBankStart[b]
                val endK = melBankEnd[b]
                val weights = melBankWeights[b]
                var acc = 0.0
                for (k in startK..endK) {
                    val re = fftRe[k]
                    val im = fftIm[k]
                    acc += (re * re + im * im) * weights[k - startK]
                }
                melPowers[b] = acc
                totalMelPow += acc
            }
            if (totalMelPow > 1e-12) {
                val invMel = 1.0 / totalMelPow
                for (b in 0 until MEL_BANDS) {
                    melPowers[b] = ln(melPowers[b] * invMel + 1e-7)
                }
                for (c in 0 until TIMBRE_DIMS) {
                    val row = DCT_MATRIX[c]
                    var coeff = 0.0
                    for (b in 0 until MEL_BANDS) {
                        coeff += row[b] * melPowers[b]
                    }
                    timbreWeightedSum[c] += tanh(coeff / TIMBRE_SCALE) * w
                }
                timbreWeightSum += w
            }
        }

        val flux = if (hasPrevSpectrum) {
            val kickMean = if (kickCount > 0) kickSum / kickCount else 0.0
            val highMean = if (highCount > 0) highSum / highCount else 0.0
            val fullMean = if (fullCount > 0) fullSum / fullCount else 0.0
            (0.50 * kickMean + 0.35 * highMean + 0.15 * fullMean).toFloat()
        } else {
            0f
        }
        frameBeatFlux[frameCount] = flux
        hasPrevSpectrum = true
        frameCount++
        fftFill = 0
        stridePos = 0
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

    /** 基于局部均值扣除后的瞬态起音峰与频带起音通量，经二次平滑饱和映射为响度无关且不顶死的打击感。 */
    private fun computePercussiveness(activeRms: Double): Float {
        val frameFloor = maxOf(ACTIVE_FRAME_RMS.toDouble(), activeRms * 0.12)
        var count = 0
        for (i in 1 until frameCount) {
            if (segmentIds[i] == segmentIds[i - 1] && frameRms[i] >= frameFloor) {
                count++
            }
        }
        if (count < 4) return 0f
        val fluxVals = FloatArray(count)
        val onsetVals = FloatArray(count)
        var idx = 0
        for (i in 1 until frameCount) {
            val seg = segmentIds[i]
            if (seg != segmentIds[i - 1] || frameRms[i] < frameFloor) continue
            val v = frameBeatFlux[i]
            fluxVals[idx] = v
            val left = (i - 5).coerceAtLeast(0)
            val right = (i + 5).coerceAtMost(frameCount - 1)
            var sum = 0.0
            var cnt = 0
            for (j in left..right) {
                if (segmentIds[j] == seg) {
                    sum += frameBeatFlux[j]
                    cnt++
                }
            }
            val localMean = if (cnt > 0) (sum / cnt).toFloat() else 0f
            onsetVals[idx] = (v - localMean).coerceAtLeast(0f)
            idx++
        }
        fluxVals.sort()
        onsetVals.sort()
        val p85Flux = fluxVals[((count - 1) * 0.85).toInt()].toDouble()
        val p85Onset = onsetVals[((count - 1) * 0.85).toInt()].toDouble()
        val p95Onset = onsetVals[((count - 1) * 0.95).toInt()].toDouble()
        val raw = (0.40 * (p85Onset / 0.24) + 0.35 * (p95Onset / 0.42) + 0.25 * (p85Flux / 0.50))
            .coerceAtLeast(0.0)
        return tanh(raw * 0.85).coerceIn(0.0, 1.0).toFloat()
    }

    private fun logFreqNorm(hz: Double): Double {
        val clamped = hz.coerceIn(BRIGHTNESS_MIN_HZ, BRIGHTNESS_MAX_HZ)
        return (ln(clamped / BRIGHTNESS_MIN_HZ) / LOG_FREQ_SPAN).coerceIn(0.0, 1.0)
    }

    private fun estimateTempoAndClarity(): Pair<Float, Float> {
        if (frameCount < 60) return DEFAULT_BPM to 0f

        var maxFlux = 0f
        for (i in 1 until frameCount) {
            if (segmentIds[i] == segmentIds[i - 1] && frameBeatFlux[i] > maxFlux) {
                maxFlux = frameBeatFlux[i]
            }
        }
        if (maxFlux <= 0.01f) return DEFAULT_BPM to 0f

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
                    sum += frameBeatFlux[j]
                    cnt++
                }
            }
            val mean = if (cnt > 0) (sum / cnt).toFloat() else 0f
            val valRect = (frameBeatFlux[i] - mean).coerceAtLeast(0f)
            onset[i] = valRect
            if (valRect > maxOnset) maxOnset = valRect
        }
        if (maxOnset <= 1e-4f) return DEFAULT_BPM to 0f

        for (i in 1 until frameCount) {
            val v = onset[i] / maxOnset
            onset[i] = v
            onsetEnergy += v * v
        }
        if (onsetEnergy <= 0.15) return DEFAULT_BPM to 0f

        val minLag = (60.0 / (MAX_BPM * frameDurationSec)).toInt().coerceAtLeast(4)
        val maxLag = (60.0 / (MIN_BPM * frameDurationSec)).toInt().coerceAtMost(frameCount - 4)
        if (minLag >= maxLag) return DEFAULT_BPM to 0f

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

        if (bestLag <= 0 || bestScore <= 1e-4) return DEFAULT_BPM to 0f

        val corr0 = onsetEnergy / (frameCount - 1).coerceAtLeast(1).toDouble()
        var corrSum = 0.0
        var corrCount = 0
        for (lag in minLag..maxLag) {
            corrSum += corrArr[lag]
            corrCount++
        }
        val avgCorr = if (corrCount > 0) corrSum / corrCount else 0.0
        val peakCorr = corrArr[bestLag]
        val rawClarity = (peakCorr / corr0.coerceAtLeast(1e-6)).coerceIn(0.0, 1.0)
        val prominence = ((peakCorr - avgCorr) / (corr0 - avgCorr).coerceAtLeast(1e-6)).coerceIn(0.0, 1.0)
        val onsetStrength = ((maxOnset - 0.015f) / 0.12f).coerceIn(0f, 1f)
        val pulseClarity = ((0.65 * rawClarity + 0.35 * prominence) * onsetStrength)
            .coerceIn(0.0, 1.0)
            .toFloat()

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
        val bpm = (60.0 / (refinedLag * frameDurationSec)).toFloat().coerceIn(MIN_BPM, MAX_BPM)
        return bpm to pulseClarity
    }

    private fun fftInPlace(re: DoubleArray, im: DoubleArray) {
        for (i in 0 until FFT_SIZE) {
            val j = BIT_REV[i]
            if (j > i) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var size = 2
        while (size <= FFT_SIZE) {
            val half = size shr 1
            val step = FFT_SIZE / size
            var start = 0
            while (start < FFT_SIZE) {
                var k = 0
                var tw = 0
                while (k < half) {
                    val wr = TWIDDLE_COS[tw]
                    val wi = TWIDDLE_SIN[tw]
                    val even = start + k
                    val odd = even + half
                    val tr = wr * re[odd] - wi * im[odd]
                    val ti = wr * im[odd] + wi * re[odd]
                    re[odd] = re[even] - tr
                    im[odd] = im[even] - ti
                    re[even] += tr
                    im[even] += ti
                    k++
                    tw += step
                }
                start += size
            }
            size = size shl 1
        }
    }

    companion object {
        const val FRAMES_PER_SEC = 50
        const val MAX_FRAMES = 1600
        const val MIN_BPM = 60f
        const val MAX_BPM = 190f
        const val DEFAULT_BPM = 105f
        private const val FFT_SIZE = 512
        private const val FFT_HALF = FFT_SIZE / 2
        private const val ACTIVE_FRAME_RMS = 0.003f
        private const val BRIGHTNESS_MIN_HZ = 200.0
        private const val BRIGHTNESS_MAX_HZ = 8000.0
        private const val MEL_BANDS = 16
        private const val TIMBRE_DIMS = 6
        private const val MEL_MIN_HZ = 100.0
        private const val MEL_MAX_HZ = 8000.0
        private const val TIMBRE_SCALE = 10.0
        private val LOG_FREQ_SPAN = ln(BRIGHTNESS_MAX_HZ / BRIGHTNESS_MIN_HZ)
        private val LOG_FLATNESS_SPAN = ln(26.0)
        private const val SILENCE_MEAN_SQ = 1e-7

        private fun hzToMel(hz: Double): Double = 2595.0 * log10(1.0 + hz / 700.0)
        private fun melToHz(mel: Double): Double = 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0)

        private val DCT_MATRIX = Array(TIMBRE_DIMS) { c ->
            val order = c + 1
            val scale = sqrt(2.0 / MEL_BANDS)
            DoubleArray(MEL_BANDS) { b ->
                scale * cos(PI * order * (b + 0.5) / MEL_BANDS)
            }
        }

        private val HANN_WINDOW = FloatArray(FFT_SIZE) { i ->
            (0.5 * (1.0 - cos(2.0 * PI * i / (FFT_SIZE - 1)))).toFloat()
        }
        private val BIT_REV = IntArray(FFT_SIZE) { i ->
            var x = i
            var r = 0
            repeat(9) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            r
        }
        private val TWIDDLE_COS = DoubleArray(FFT_HALF) { k -> cos(-2.0 * PI * k / FFT_SIZE) }
        private val TWIDDLE_SIN = DoubleArray(FFT_HALF) { k -> sin(-2.0 * PI * k / FFT_SIZE) }
    }

    private fun buildMelFilterBank(binHz: Double, nyquistHz: Double): Array<FloatArray> {
        val maxHz = nyquistHz.coerceAtMost(MEL_MAX_HZ).coerceAtLeast(MEL_MIN_HZ + 200.0)
        val melLo = hzToMel(MEL_MIN_HZ)
        val melHi = hzToMel(maxHz)
        val centers = DoubleArray(MEL_BANDS + 2) { i ->
            melToHz(melLo + (melHi - melLo) * i / (MEL_BANDS + 1))
        }
        return Array(MEL_BANDS) { b ->
            val leftHz = centers[b]
            val centerHz = centers[b + 1]
            val rightHz = centers[b + 2]
            val startK = (leftHz / binHz).toInt().coerceIn(1, FFT_HALF)
            val endK = (kotlin.math.ceil(rightHz / binHz)).toInt().coerceIn(startK, FFT_HALF)
            melBankStart[b] = startK
            melBankEnd[b] = endK
            val leftSpan = (centerHz - leftHz).coerceAtLeast(1e-6)
            val rightSpan = (rightHz - centerHz).coerceAtLeast(1e-6)
            FloatArray(endK - startK + 1) { idx ->
                val hz = (startK + idx) * binHz
                val w = when {
                    hz <= leftHz || hz >= rightHz -> 0.0
                    hz <= centerHz -> (hz - leftHz) / leftSpan
                    else -> (rightHz - hz) / rightSpan
                }
                w.toFloat()
            }
        }
    }
}
