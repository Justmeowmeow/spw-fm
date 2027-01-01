import com.xuncorp.spw.workshop.gradle.PluginPermission
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.internal.KaptGenerateStubsTask

plugins {
    id("java-library")
    id("org.jetbrains.kotlin.kapt")
    alias(libs.plugins.jetbrains.kotlin.jvm)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.spw.workshop)
}

val pluginVersion = "0.12.1"

group = "com.spw.fm"
version = pluginVersion

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

val buildInfoDir = layout.buildDirectory.dir("generated/source/buildInfo/kotlin")

val generateBuildInfo = tasks.register("generateBuildInfo") {
    inputs.property("pluginVersion", pluginVersion)
    outputs.dir(buildInfoDir)
    doLast {
        val outFile = buildInfoDir.get().file("com/spw/fm/BuildInfo.kt").asFile
        outFile.parentFile.mkdirs()
        outFile.writeText(
            """
            package com.spw.fm

            internal object BuildInfo {
                const val VERSION: String = "$pluginVersion"
                const val USER_AGENT: String = "SaltFM-SPW/$pluginVersion"
            }
            """.trimIndent() + "\n",
            Charsets.UTF_8
        )
    }
}

sourceSets {
    main {
        kotlin.srcDir(generateBuildInfo)
    }
}

tasks.processResources {
    from(projectDir) {
        include("LICENSE", "THIRD_PARTY_NOTICES.md")
        into("META-INF")
    }
    inputs.property("pluginVersion", pluginVersion)
    filesMatching("preference_config.json") {
        filter { line -> line.replace("__PLUGIN_VERSION__", pluginVersion) }
    }
}

kotlin {
    jvmToolchain(25)

    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
        freeCompilerArgs.add("-jvm-default=no-compatibility")
    }
}

tasks.withType<KaptGenerateStubsTask>().configureEach {
    compilerOptions.freeCompilerArgs.set(listOf("-jvm-default=no-compatibility"))
}

dependencies {
    compileOnly(kotlin("stdlib"))

    compileOnly(libs.spw.workshop.api)
    kapt(libs.spw.workshop.api)

    // 复用 SPW 宿主的 Compose 与 SaltUI 运行时，不打进插件 lib/
    compileOnly(libs.compose.runtime)
    compileOnly(libs.compose.foundation)
    compileOnly(libs.compose.ui)
    compileOnly(libs.salt.ui)

    implementation(libs.org.json)

    testImplementation(kotlin("test"))
    testImplementation(libs.spw.workshop.api)
    testImplementation(libs.compose.runtime)
    testImplementation(libs.compose.foundation)
    testImplementation(libs.compose.ui)
    testImplementation(libs.salt.ui)
}

val testHostSymbolVerifier = tasks.register<JavaExec>("testHostSymbolVerifier") {
    group = "verification"
    description = "Run offline reflection/Hook contract verifier fixtures with JDK 25"
    javaLauncher.set(javaToolchains.launcherFor {
        languageVersion.set(JavaLanguageVersion.of(25))
    })
    mainClass.set("scripts/VerifyHostSymbolsTest.java")
    workingDir(layout.projectDirectory)
    args(layout.projectDirectory.dir(".tmp/test-data").asFile.absolutePath)
}

tasks.test {
    dependsOn(testHostSymbolVerifier)
    useJUnitPlatform()
    systemProperty("spw.fm.test.workspace", layout.projectDirectory.dir(".tmp/test-data").asFile.absolutePath)
}

tasks.register("exportOfflineAbiClasspath") {
    group = "verification"
    description = "Export compileOnly classpath jars for offline CI bytecode ABI verification"
    val outputFile = layout.buildDirectory.file("tmp/offline-abi-classpath.txt")
    outputs.file(outputFile)
    doLast {
        val target = outputFile.get().asFile
        target.parentFile.mkdirs()
        val jars = configurations.compileClasspath.get().files
            .filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
            .sortedBy { it.absolutePath }
            .joinToString("\n") { it.absolutePath }
        target.writeText(jars + "\n", Charsets.UTF_8)
    }
}

spmod {
    PluginClass = "com.spw.fm.SaltFmPlugin"
    PluginId = "com.spw.fm"
    PluginName = "Salt FM"
    PluginDescription = "纯本地私人电台插件，基于本地曲库与听歌反馈提供打开即播的私人电台与分类频道"
    PluginVersion = pluginVersion
    PluginProvider = "Salt FM"
    PluginHasConfig = true
    PluginOpenSourceUrl = "https://github.com/Justmeowmeow/spw-fm"
    PluginPermissions = listOf(
        PluginPermission.LIBRARY_READ,
        PluginPermission.CLASS_TRANSFORM
    )
}
