package com.spw.fm.acoustic

import com.spw.fm.engine.*
import com.spw.fm.store.*

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Files
import java.nio.file.Path

/**
 * 通过 Java 25 FFM 复用 SPW 宿主自带的 bass.dll 进行只读流式解码采样。
 * - 零 FFmpeg 捆绑；不修改音频文件；**严禁调用 BASS_Free()**。
 * - 单曲最多抽样中段 3 个窗口（总计 <= 30s），固定复用单个 16 KB 缓冲。
 * - 原生库不可用或拒绝访问时安全降级为 isAvailable() == false。
 */
internal class SpwBassStreamExtractor : AcousticStreamExtractor {
    private class BassBindings(
        val streamCreateFile: MethodHandle,
        val streamFree: MethodHandle,
        val channelGetInfo: MethodHandle,
        val channelGetLength: MethodHandle,
        val channelSetPosition: MethodHandle,
        val channelGetData: MethodHandle,
        val errorGetCode: MethodHandle,
        val init: MethodHandle,
        val pluginLoad: MethodHandle?
    )

    private val initLock = Any()
    @Volatile
    private var initAttempted = false
    @Volatile
    private var bindings: BassBindings? = null
    @Volatile
    private var pluginsLoaded = false
    @Volatile
    private var resourceDir: Path? = null

    override fun isAvailable(): Boolean = ensureBindings() != null

    override fun extract(filePath: String, shouldCancel: () -> Boolean): AcousticVector? {
        if (filePath.isBlank() || shouldCancel()) return null
        val api = ensureBindings() ?: return null
        loadCompanionPluginsIfNeeded(api)

        return try {
            Arena.ofConfined().use { arena ->
                val pathBytes = utf16NullTerminated(filePath)
                val pathSeg = arena.allocate(pathBytes.size.toLong())
                pathSeg.copyFrom(MemorySegment.ofArray(pathBytes))

                val createFlags = BASS_STREAM_DECODE or BASS_SAMPLE_FLOAT or BASS_UNICODE
                var handle = api.streamCreateFile.invokeExact(0, pathSeg, 0L, 0L, createFlags) as Int
                if (handle == 0) {
                    val err = api.errorGetCode.invokeExact() as Int
                    if (err == BASS_ERROR_INIT) {
                        // 仅在宿主尚未初始化任何 BASS 设备时尝试无声设备 0，绝不影响宿主输出
                        val ok = api.init.invokeExact(0, 44100, 0, MemorySegment.NULL, MemorySegment.NULL) as Int
                        if (ok != 0) {
                            handle = api.streamCreateFile.invokeExact(0, pathSeg, 0L, 0L, createFlags) as Int
                        }
                    }
                }
                if (handle == 0) return@use null

                try {
                    val infoSeg = arena.allocate(CHANNEL_INFO_SIZE, 8L)
                    val gotInfo = api.channelGetInfo.invokeExact(handle, infoSeg) as Int
                    if (gotInfo == 0) return@use null

                    val freq = infoSeg.get(ValueLayout.JAVA_INT, 0L)
                    val chans = infoSeg.get(ValueLayout.JAVA_INT, 4L)
                    if (freq <= 0 || chans <= 0 || chans > 16) return@use null

                    val frameBytes = chans.toLong() * 4L
                    val bytesPerSec = freq.toLong() * frameBytes
                    if (bytesPerSec <= 0L) return@use null

                    val totalBytes = api.channelGetLength.invokeExact(handle, BASS_POS_BYTE) as Long
                    val windows = buildSampleWindows(totalBytes, bytesPerSec, frameBytes)
                    val analyzer = StreamingAcousticAnalyzer(sampleRate = freq, channels = chans)

                    // 固定复用单个 16 KB PCM 缓冲，控制堆与原生内存开销
                    val nativeBuf = arena.allocate(BUFFER_BYTES, 4L)
                    val floatBuf = FloatArray(BUFFER_FLOATS)
                    val maxTotalReadBytes = MAX_TOTAL_SAMPLE_SEC * bytesPerSec
                    var totalReadBytes = 0L

                    for ((windowIndex, window) in windows.withIndex()) {
                        val (startOffset, windowBytes) = window
                        if (shouldCancel() || totalReadBytes >= maxTotalReadBytes) break
                        if (windowIndex > 0) {
                            analyzer.beginSegment()
                        }
                        if (startOffset > 0L) {
                            api.channelSetPosition.invokeExact(handle, startOffset, BASS_POS_BYTE) as Int
                        }
                        var windowRead = 0L
                        while (windowRead < windowBytes && totalReadBytes < maxTotalReadBytes) {
                            if (shouldCancel()) return@use null
                            val remaining = minOf(
                                BUFFER_BYTES,
                                windowBytes - windowRead,
                                maxTotalReadBytes - totalReadBytes
                            ).toInt()
                            val aligned = (remaining / frameBytes.toInt()) * frameBytes.toInt()
                            if (aligned <= 0) break

                            val got = api.channelGetData.invokeExact(handle, nativeBuf, aligned) as Int
                            if (got <= 0 || got == -1) break

                            val floatCount = got / 4
                            if (floatCount > 0) {
                                MemorySegment.copy(nativeBuf, ValueLayout.JAVA_FLOAT, 0L, floatBuf, 0, floatCount)
                                analyzer.feed(floatBuf, floatCount)
                            }
                            windowRead += got.toLong()
                            totalReadBytes += got.toLong()
                        }
                    }

                    if (shouldCancel()) null else analyzer.finish()
                } finally {
                    api.streamFree.invokeExact(handle) as Int
                }
            }
        } catch (error: UnsatisfiedLinkError) {
            disableWithWarning("bass-call-link", "声学解码调用不可用", error)
            null
        } catch (error: IllegalCallerException) {
            disableWithWarning("bass-call-caller", "原生声学解码访问被拒绝", error)
            null
        } catch (error: SecurityException) {
            disableWithWarning("bass-call-sec", "原生声学解码权限不足", error)
            null
        } catch (error: IllegalStateException) {
            FmLog.warnOnce("bass-call-state", "声学解码会话状态异常", error)
            null
        } catch (error: Throwable) {
            if (error is Error) throw error
            FmLog.warnOnce("bass-extract-err", "单曲声学特征提取失败", error)
            null
        }
    }

    private fun buildSampleWindows(totalBytes: Long, bytesPerSec: Long, frameBytes: Long): List<Pair<Long, Long>> {
        val windowLen = WINDOW_SEC * bytesPerSec
        fun align(value: Long): Long = (value / frameBytes) * frameBytes
        if (totalBytes <= 0L) {
            return listOf(0L to align(MAX_TOTAL_SAMPLE_SEC * bytesPerSec))
        }
        val totalSec = totalBytes.toDouble() / bytesPerSec.toDouble()
        return when {
            totalSec >= 35.0 -> listOf(
                align((totalBytes * 0.25).toLong()) to align(windowLen),
                align((totalBytes * 0.45).toLong()) to align(windowLen),
                align((totalBytes * 0.60).toLong()) to align(windowLen)
            )
            totalSec >= 12.0 -> listOf(
                align((totalBytes * 0.15).toLong()) to align(minOf(totalBytes, MAX_TOTAL_SAMPLE_SEC * bytesPerSec))
            )
            else -> listOf(0L to align(minOf(totalBytes, MAX_TOTAL_SAMPLE_SEC * bytesPerSec)))
        }
    }

    private fun ensureBindings(): BassBindings? {
        if (initAttempted) return bindings
        synchronized(initLock) {
            if (initAttempted) return bindings
            initAttempted = true
            bindings = try {
                val linker = Linker.nativeLinker()
                val resDir = locateHostResourcesDir()
                resourceDir = resDir
                val lookup = resolveBassLookup(resDir)
                if (lookup == null) {
                    null
                } else {
                    fun find(name: String, descriptor: FunctionDescriptor): MethodHandle {
                        val symbol = lookup.find(name).orElseThrow { UnsatisfiedLinkError("Missing symbol: $name") }
                        return linker.downcallHandle(symbol, descriptor)
                    }

                    BassBindings(
                        streamCreateFile = find(
                            "BASS_StreamCreateFile",
                            FunctionDescriptor.of(
                                ValueLayout.JAVA_INT,
                                ValueLayout.JAVA_INT,
                                ValueLayout.ADDRESS,
                                ValueLayout.JAVA_LONG,
                                ValueLayout.JAVA_LONG,
                                ValueLayout.JAVA_INT
                            )
                        ),
                        streamFree = find(
                            "BASS_StreamFree",
                            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
                        ),
                        channelGetInfo = find(
                            "BASS_ChannelGetInfo",
                            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS)
                        ),
                        channelGetLength = find(
                            "BASS_ChannelGetLength",
                            FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
                        ),
                        channelSetPosition = find(
                            "BASS_ChannelSetPosition",
                            FunctionDescriptor.of(
                                ValueLayout.JAVA_INT,
                                ValueLayout.JAVA_INT,
                                ValueLayout.JAVA_LONG,
                                ValueLayout.JAVA_INT
                            )
                        ),
                        channelGetData = find(
                            "BASS_ChannelGetData",
                            FunctionDescriptor.of(
                                ValueLayout.JAVA_INT,
                                ValueLayout.JAVA_INT,
                                ValueLayout.ADDRESS,
                                ValueLayout.JAVA_INT
                            )
                        ),
                        errorGetCode = find(
                            "BASS_ErrorGetCode",
                            FunctionDescriptor.of(ValueLayout.JAVA_INT)
                        ),
                        init = find(
                            "BASS_Init",
                            FunctionDescriptor.of(
                                ValueLayout.JAVA_INT,
                                ValueLayout.JAVA_INT,
                                ValueLayout.JAVA_INT,
                                ValueLayout.JAVA_INT,
                                ValueLayout.ADDRESS,
                                ValueLayout.ADDRESS
                            )
                        ),
                        pluginLoad = lookup.find("BASS_PluginLoad").map { sym ->
                            linker.downcallHandle(
                                sym,
                                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
                            )
                        }.orElse(null)
                    )
                }
            } catch (error: UnsatisfiedLinkError) {
                FmLog.warnOnce("bass-init-link", "未找到宿主声学解码库，仅使用元数据推荐", error)
                null
            } catch (error: IllegalCallerException) {
                FmLog.warnOnce("bass-init-caller", "原生声学解码访问受限，仅使用元数据推荐", error)
                null
            } catch (error: SecurityException) {
                FmLog.warnOnce("bass-init-sec", "无权加载宿主声学解码库，仅使用元数据推荐", error)
                null
            } catch (error: IllegalStateException) {
                FmLog.warnOnce("bass-init-state", "初始化声学解码库失败，仅使用元数据推荐", error)
                null
            }
            return bindings
        }
    }

    private fun resolveBassLookup(resDir: Path?): SymbolLookup? {
        if (resDir != null) {
            val dll = resDir.resolve("bass.dll")
            if (Files.isRegularFile(dll)) {
                return SymbolLookup.libraryLookup(dll, Arena.global())
            }
        }
        val loader = SymbolLookup.loaderLookup()
        if (loader.find("BASS_StreamCreateFile").isPresent) {
            return loader
        }
        return null
    }

    private fun loadCompanionPluginsIfNeeded(api: BassBindings) {
        if (pluginsLoaded) return
        val dir = resourceDir ?: run {
            pluginsLoaded = true
            return
        }
        val loadFn = api.pluginLoad ?: run {
            pluginsLoaded = true
            return
        }
        synchronized(initLock) {
            if (pluginsLoaded) return
            pluginsLoaded = true
            try {
                Arena.ofConfined().use { arena ->
                    for (name in COMPANION_PLUGINS) {
                        val dll = dir.resolve(name)
                        if (!Files.isRegularFile(dll)) continue
                        val bytes = utf16NullTerminated(dll.toAbsolutePath().toString())
                        val seg = arena.allocate(bytes.size.toLong())
                        seg.copyFrom(MemorySegment.ofArray(bytes))
                        loadFn.invokeExact(seg, BASS_UNICODE) as Int
                    }
                }
            } catch (error: Throwable) {
                if (error is Error) throw error
                FmLog.warnOnce("bass-plugins-warn", "加载部分格式解码插件失败", error)
            }
        }
    }

    private fun locateHostResourcesDir(): Path? {
        val candidates = buildList {
            ProcessHandle.current().info().command().ifPresent { cmd ->
                val exeDir = runCatching { Path.of(cmd).toAbsolutePath().parent }.getOrNull()
                if (exeDir != null) {
                    add(exeDir.resolve("app").resolve("resources"))
                    add(exeDir.resolve("resources"))
                    exeDir.parent?.let { add(it.resolve("app").resolve("resources")) }
                }
            }
            val userDir = System.getProperty("user.dir")
            if (!userDir.isNullOrBlank()) {
                val base = Path.of(userDir).toAbsolutePath()
                add(base.resolve("app").resolve("resources"))
                add(base.resolve("resources"))
            }
        }
        return candidates.firstOrNull { Files.isRegularFile(it.resolve("bass.dll")) }
    }

    private fun utf16NullTerminated(text: String): ByteArray {
        val raw = text.toByteArray(Charsets.UTF_16LE)
        return raw.copyOf(raw.size + 2)
    }

    private fun disableWithWarning(key: String, msg: String, error: Throwable) {
        synchronized(initLock) {
            bindings = null
        }
        FmLog.warnOnce(key, msg, error)
    }

    companion object {
        private const val BASS_SAMPLE_FLOAT = 0x100
        private const val BASS_STREAM_DECODE = 0x200000
        private const val BASS_UNICODE = 0x80000000.toInt()
        private const val BASS_POS_BYTE = 0
        private const val BASS_ERROR_INIT = 8

        private const val CHANNEL_INFO_SIZE = 64L
        private const val WINDOW_SEC = 10L
        private const val MAX_TOTAL_SAMPLE_SEC = 30L
        private const val BUFFER_FLOATS = 4096
        private const val BUFFER_BYTES = BUFFER_FLOATS * 4L

        private val COMPANION_PLUGINS = listOf(
            "bassflac.dll",
            "bassalac.dll",
            "bassape.dll",
            "bassopus.dll",
            "bassdsd.dll",
            "bass_dts.dll"
        )
    }
}
