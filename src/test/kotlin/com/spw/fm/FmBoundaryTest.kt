package com.spw.fm

import java.lang.classfile.ClassFile
import java.lang.classfile.instruction.FieldInstruction
import java.lang.classfile.instruction.InvokeDynamicInstruction
import java.lang.classfile.instruction.InvokeInstruction
import java.lang.constant.DirectMethodHandleDesc
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FmBoundaryTest {
    private val localPackage = "com/spw/fm/"
    private val sdk = "com/xuncorp/spw/workshop/api/WorkshopApi"

    @Test
    fun `core pure utilities and domain services have no Compose SaltUI WorkshopApi or bridge references`() {
        val pureClasses = listOf(
            "FmLog", "FmLogBuffer", "FmLogExport", "HookLifetime", "FmUiState",
            "TrackKeyRules", "LibrarySnapshot", "MetadataFeatureExtractor",
            "ChannelCatalog", "RecommendationEngine", "FmSessionCoordinator", "FmSessionState",
            "JsonFileAccess", "NioJsonFileAccess", "VersionedJsonDocument",
            "FmSettingsStore", "TasteProfileStore",
            "StreamingAcousticAnalyzer", "AcousticIndexStore", "AcousticIndexCoordinator",
            "AcousticIndexStatus", "AcousticCacheEntry", "AcousticIndexSnapshot", "TagCoverageReport",
            "FmProfileBackup", "AcousticMood", "AcousticMoodCalibration", "TimeSlot", "RecommendationPick",
            "HostPlaylistSummary", "FmHistoryItem"
        )
        for (name in pureClasses) {
            val forbidden = references(name).filter {
                it.owner.startsWith("androidx/compose/") ||
                    it.owner.startsWith(sdk) ||
                    it.owner.startsWith(localPackage + "Spw") ||
                    it.owner.startsWith("com/moriafly/salt/")
            }
            assertEquals(emptyList(), forbidden, name)
        }
    }

    @Test
    fun `FmIcons never calls Path_nonAndroidKt or zero-arg PathParser toPath`() {
        val refs = references("FmIconsKt")
        val forbidden = refs.filter {
            (it.owner == "androidx/compose/ui/graphics/Path_nonAndroidKt" && it.member == "Path") ||
                (it.owner == "androidx/compose/ui/graphics/vector/PathParser" && it.member == "toPath" && it.descriptor == "()Landroidx/compose/ui/graphics/Path;")
        }
        assertEquals(emptyList(), forbidden)
        assertTrue(refs.any { it.owner == localPackage + "FmIconsKt" && it.member == "newComposePath" })
    }

    @Test
    fun `no plugin class calls forbidden jdk httpserver or foundation LazyColumn`() {
        val packagePath = Path.of(FmLog::class.java.protectionDomain.codeSource.location.toURI()).resolve(localPackage)
        val classes = Files.list(packagePath).use { files ->
            files.filter { it.fileName.toString().endsWith(".class") }.toList()
        }
        assertTrue(classes.isNotEmpty())
        val hits = mutableListOf<String>()
        for (path in classes) {
            val model = ClassFile.of().parse(path)
            for (method in model.methods()) {
                val code = method.code().orElse(null) ?: continue
                for (inst in code) {
                    if (inst is InvokeInstruction) {
                        val owner = inst.owner().asInternalName()
                        if (owner.startsWith("com/sun/net/httpserver/")) {
                            hits += "httpserver:${model.thisClass().asInternalName()}.${method.methodName().stringValue()}"
                        }
                        if (owner.startsWith("androidx/compose/foundation/lazy/")) {
                            hits += "foundationLazy:${model.thisClass().asInternalName()}.${method.methodName().stringValue()} -> $owner"
                        }
                    }
                }
            }
        }
        assertEquals(emptyList(), hits)
    }

    @Test
    fun `SerializedHostActions explicitly overrides write methods`() {
        val declared = SerializedHostActions::class.java.declaredMethods.map { it.name }.toSet()
        // Kotlin value-class Result<Unit> mangles JVM method names as "<name>-<hash>"
        assertTrue(declared.any { it == "playTrack" || it.startsWith("playTrack-") }, "Missing playTrack in $declared")
        assertTrue(declared.any { it == "controlPlayback" || it.startsWith("controlPlayback-") }, "Missing controlPlayback in $declared")
    }

    @Test
    fun `boundary scanner detects direct and lambda references`() {
        val refs = references("FmLeakingFixture", FmLeakingFixture::class.java)
        assertTrue(refs.any { it.owner == localPackage + "FmLog" && it.member == "info" })
        assertTrue(refs.any { it.owner == sdk + "\$Playback" && it.member == "isPlaying" })
    }

    private data class Reference(val caller: String, val method: String, val owner: String, val member: String, val descriptor: String)

    private fun references(simpleName: String, anchor: Class<*> = FmLog::class.java): List<Reference> {
        val packagePath = Path.of(anchor.protectionDomain.codeSource.location.toURI()).resolve(localPackage)
        val paths = Files.list(packagePath).use { files ->
            files.filter {
                val name = it.fileName.toString()
                name == "$simpleName.class" || (name.startsWith("$simpleName\$") && name.endsWith(".class"))
            }.toList()
        }
        assertTrue(paths.isNotEmpty(), "No compiled classes for $simpleName")
        return buildList {
            for (path in paths) {
                val model = ClassFile.of().parse(path)
                for (method in model.methods()) {
                    val code = method.code().orElse(null) ?: continue
                    for (instruction in code) {
                        fun addRef(owner: String, member: String, desc: String) {
                            add(Reference(model.thisClass().asInternalName(), method.methodName().stringValue(), owner, member, desc))
                        }
                        when (instruction) {
                            is InvokeInstruction -> addRef(instruction.owner().asInternalName(), instruction.name().stringValue(), instruction.type().stringValue())
                            is FieldInstruction -> addRef(instruction.owner().asInternalName(), instruction.name().stringValue(), instruction.type().stringValue())
                            is InvokeDynamicInstruction -> instruction.bootstrapArgs().filterIsInstance<DirectMethodHandleDesc>().forEach {
                                addRef(it.owner().descriptorString().removePrefix("L").removeSuffix(";"), it.methodName(), it.lookupDescriptor())
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }
    }
}

private class FmLeakingFixture {
    fun direct() = FmLog.info("probe")
    fun deferred(): () -> Boolean = { com.xuncorp.spw.workshop.api.WorkshopApi.playback.isPlaying() }
}
