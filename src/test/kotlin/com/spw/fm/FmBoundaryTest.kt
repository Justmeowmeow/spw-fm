package com.spw.fm

import com.spw.fm.engine.*
import com.spw.fm.acoustic.*
import com.spw.fm.store.*
import com.spw.fm.host.*
import com.spw.fm.ui.*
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

    private fun mainClassesRoot(): Path {
        // Resolve the main compiled output directory via SaltFmPlugin (guaranteed in root package)
        return Path.of(SaltFmPlugin::class.java.protectionDomain.codeSource.location.toURI()).resolve(localPackage)
    }

    private fun walkClassFiles(dir: Path): List<Path> {
        if (!Files.isDirectory(dir)) return emptyList()
        return Files.walk(dir).use { stream ->
            stream.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".class") }.toList()
        }
    }

    @Test
    fun `engine store and acoustic subpackages have zero Compose SaltUI WorkshopApi host or ui references`() {
        val root = mainClassesRoot()
        val purePackages = listOf("engine", "store", "acoustic")
        val forbiddenRefs = mutableListOf<String>()
        for (pkg in purePackages) {
            val classes = walkClassFiles(root.resolve(pkg))
            assertTrue(classes.isNotEmpty(), "Expected compiled classes in com.spw.fm.$pkg")
            for (path in classes) {
                for (ref in referencesInClassFile(path)) {
                    val bad = ref.owner.startsWith("androidx/compose/") ||
                        ref.owner.startsWith("com/moriafly/salt/") ||
                        ref.owner.startsWith(sdk) ||
                        ref.owner.startsWith("${localPackage}host/") ||
                        ref.owner.startsWith("${localPackage}ui/")
                    if (bad) {
                        forbiddenRefs += "$pkg: ${ref.caller}.${ref.method} -> ${ref.owner}.${ref.member}"
                    }
                }
            }
        }
        assertEquals(emptyList(), forbiddenRefs)
    }

    @Test
    fun `host subpackage never depends on ui subpackage`() {
        val hostClasses = walkClassFiles(mainClassesRoot().resolve("host"))
        assertTrue(hostClasses.isNotEmpty(), "Expected compiled classes in com.spw.fm.host")
        val violations = mutableListOf<String>()
        for (path in hostClasses) {
            for (ref in referencesInClassFile(path)) {
                if (ref.owner.startsWith("${localPackage}ui/")) {
                    violations += "${ref.caller}.${ref.method} -> ${ref.owner}.${ref.member}"
                }
            }
        }
        assertEquals(emptyList(), violations)
    }

    @Test
    fun `FmIcons never calls Path_nonAndroidKt or zero-arg PathParser toPath`() {
        val uiDir = mainClassesRoot().resolve("ui")
        val iconClasses = Files.list(uiDir).use { files ->
            files.filter {
                val n = it.fileName.toString()
                n == "FmIconsKt.class" || (n.startsWith("FmIconsKt\$") && n.endsWith(".class"))
            }.toList()
        }
        assertTrue(iconClasses.isNotEmpty(), "Expected compiled FmIconsKt classes in com.spw.fm.ui")
        val refs = iconClasses.flatMap(::referencesInClassFile)
        val forbidden = refs.filter {
            (it.owner == "androidx/compose/ui/graphics/Path_nonAndroidKt" && it.member == "Path") ||
                (it.owner == "androidx/compose/ui/graphics/vector/PathParser" && it.member == "toPath" && it.descriptor == "()Landroidx/compose/ui/graphics/Path;")
        }
        assertEquals(emptyList(), forbidden)
        assertTrue(refs.any { it.owner == "${localPackage}ui/FmIconsKt" && it.member == "newComposePath" })
    }

    @Test
    fun `no plugin class recursively calls forbidden jdk httpserver or foundation LazyColumn`() {
        val classes = walkClassFiles(mainClassesRoot())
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
        val fixtureDir = Path.of(FmLeakingFixture::class.java.protectionDomain.codeSource.location.toURI()).resolve(localPackage)
        val fixtureFiles = Files.list(fixtureDir).use { files ->
            files.filter {
                val n = it.fileName.toString()
                n == "FmLeakingFixture.class" || (n.startsWith("FmLeakingFixture\$") && n.endsWith(".class"))
            }.toList()
        }
        val refs = fixtureFiles.flatMap(::referencesInClassFile)
        assertTrue(refs.any { it.owner == "${localPackage}store/FmLog" && it.member == "info" })
        assertTrue(refs.any { it.owner == "$sdk\$Playback" && it.member == "isPlaying" })
    }

    private data class Reference(val caller: String, val method: String, val owner: String, val member: String, val descriptor: String)

    private fun referencesInClassFile(path: Path): List<Reference> = buildList {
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

private class FmLeakingFixture {
    fun direct() = FmLog.info("probe")
    fun deferred(): () -> Boolean = { com.xuncorp.spw.workshop.api.WorkshopApi.playback.isPlaying() }
}
