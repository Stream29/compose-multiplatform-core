@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import java.security.MessageDigest
import java.util.HexFormat
import javax.inject.Inject

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
    `maven-publish`
}

group = "org.jetbrains.compose.ui"
// No official-coordinate or uncommitted publication default.
version = providers.gradleProperty("forkVersion").get().also {
    check(it.matches(Regex("""1\.11\.1-kodex\.[0-9a-f]{12}"""))) {
        "A reviewed immutable producer commit/version is required."
    }
}

// Gradle writes candidates to a task-local repository only. The separate publisher
// validates the complete payload and refuses an existing or partially uploaded version.
val requestedTasks = gradle.startParameter.taskNames.toList()
tasks.withType<org.gradle.api.publish.maven.tasks.AbstractPublishToMaven>().configureEach {
    doFirst {
        check(name == "publishWasmJsPublicationToForkStagingRepository") {
            "Only the ui-text Wasm leaf may be staged; use the immutable publisher for remote uploads."
        }
        check(requestedTasks.contains(":ui-text:publishWasmJsPublicationToForkStagingRepository")) {
            "Stage ui-text explicitly via :ui-text:publishWasmJsPublicationToForkStagingRepository."
        }
    }
}

publishing {
    repositories {
        maven {
            name = "forkStaging"
            url = rootProject.layout.buildDirectory.dir("fork-staging").get().asFile.toURI()
        }
    }
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("Compose UI Text Wasm — Kodex prepared typeface support")
            description.set("Compose UI Text 1.11.1 with the pinned Kodex PreparedTypeface support.")
            url.set("https://github.com/Stream29/compose-multiplatform-core/tree/kodex-ui-wasm")
            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                }
            }
        }
    }
}

tasks.withType<org.gradle.api.tasks.bundling.AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

check(libs.versions.compose.multiplatform.get() == "1.11.1") {
    "Review the Compose UI Text source pin, build dependencies and compatibility patch before upgrading."
}

@CacheableTask
abstract class PrepareComposeUiText : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val upstreamArchive: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val compatibilityPatch: RegularFileProperty

    @get:OutputDirectory
    abstract val destination: DirectoryProperty

    @get:Inject
    protected abstract val archives: ArchiveOperations

    @get:Inject
    protected abstract val fileSystem: FileSystemOperations

    private fun hash(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    @TaskAction
    fun prepare() {
        val archive = upstreamArchive.get().asFile
        check(hash(archive.readBytes()) == "14fa98e386cea2e16d819c255fe27f39f68d2f60be5520a6c73353be3f9d02e3") {
            "Unexpected Compose UI Text 1.11.1 source archive."
        }
        fileSystem.sync {
            from(archives.zipTree(archive))
            into(destination)
            include(
                "commonMain/**", "skikoMain/**", "nonJvmMain/**", "webMain/**", "wasmJsMain/**",
                "META-INF/androidx/compose/ui/ui-text/LICENSE.txt",
            )
        }
        check(destination.file("META-INF/androidx/compose/ui/ui-text/LICENSE.txt").get().asFile.isFile)
        val source = destination.file(
            "skikoMain/androidx/compose/ui/text/platform/PlatformFont.skiko.kt",
        ).get().asFile
        check(hash(source.readBytes()) == "22e5efacf689e4c8c8cf827aaf9a5b6acce62a31042d1d79e8214a49f69099ee") {
            "Unexpected upstream PlatformFont.skiko.kt."
        }
        val original = source.readLines()
        val patch = compatibilityPatch.get().asFile.readLines()
        check(patch.take(2) == listOf("--- upstream/PlatformFont.skiko.kt", "+++ patched/PlatformFont.skiko.kt")) {
            "Unexpected PreparedTypeface patch header."
        }
        val result = mutableListOf<String>()
        val header = Regex("""@@ -(\d+),(\d+) \+(\d+),(\d+) @@.*""")
        var sourceIndex = 0
        var patchIndex = 2
        while (patchIndex < patch.size) {
            val match = checkNotNull(header.matchEntire(patch[patchIndex++])) { "Invalid compatibility patch hunk." }
            val (oldStart, oldCount, newStart, newCount) = match.destructured.toList().map(String::toInt)
            check(oldStart - 1 >= sourceIndex)
            result.addAll(original.subList(sourceIndex, oldStart - 1))
            sourceIndex = oldStart - 1
            check(result.size == newStart - 1)
            var consumed = 0
            var produced = 0
            while (patchIndex < patch.size && !patch[patchIndex].startsWith("@@")) {
                val line = patch[patchIndex++]
                check(line.isNotEmpty() && line[0] in " +-") { "Invalid compatibility patch line." }
                val content = line.drop(1)
                if (line[0] != '+') {
                    check(sourceIndex < original.size && original[sourceIndex++] == content) {
                        "Compose UI Text patch context no longer matches."
                    }
                    consumed++
                }
                if (line[0] != '-') { result.add(content); produced++ }
            }
            check(consumed == oldCount && produced == newCount)
        }
        result.addAll(original.subList(sourceIndex, original.size))
        val bytes = (result.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8)
        check(hash(bytes) == "e6c19a74481fdbb036193703fcee0b2b6c8034a195d57a37cf4153f760e6122e") {
            "Unexpected patched Compose UI Text source."
        }
        source.writeBytes(bytes)
    }
}

val upstreamSources = configurations.create("upstreamSources") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
    resolutionStrategy.useGlobalDependencySubstitutionRules = false
}
dependencies {
    upstreamSources("org.jetbrains.compose.ui:ui-text-wasm-js:1.11.1:sources@jar")
}
val prepareComposeUiText = tasks.register<PrepareComposeUiText>("prepareComposeUiText") {
    upstreamArchive.set(layout.file(upstreamSources.elements.map { it.single().asFile }))
    compatibilityPatch.set(layout.projectDirectory.file("prepared-typeface.patch"))
    destination.set(layout.buildDirectory.dir("generated/upstream"))
}

tasks.withType<org.gradle.api.tasks.bundling.AbstractArchiveTask>()
    .matching { it.name == "wasmJsSourcesJar" }.configureEach {
    from(rootProject.file("LICENSE.txt")) { into("META-INF/androidx/compose/ui/ui-text") }
    from("NOTICE.md") {
        into("META-INF/androidx/compose/ui/ui-text")
        rename { "KODEX-NOTICE.md" }
    }
}

kotlin {
    wasmJs {
        compilerOptions { moduleName.set("org.jetbrains.compose.ui:ui-text") }
    }
    applyDefaultHierarchyTemplate()
    compilerOptions {
        // Match upstream source-language semantics; use the product's compiler plugin.
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_3)
        freeCompilerArgs.addAll(
            "-Xexpect-actual-classes",
            "-XXLanguage:+AllowAnyAsAnActualTypeForExpectInterface",
            "-XXLanguage:+JsAllowImplementingFunctionInterface",
            "-Xklib-relative-path-base=${layout.buildDirectory.dir("generated/upstream").get().asFile.absolutePath}",
        )
        optIn.addAll(
            "kotlin.RequiresOptIn", "kotlin.experimental.ExperimentalTypeInference",
            "kotlin.contracts.ExperimentalContracts", "kotlin.js.ExperimentalWasmJsInterop",
            "androidx.compose.ui.ExperimentalComposeUiApi", "androidx.compose.ui.InternalComposeUiApi",
            "androidx.compose.ui.text.ExperimentalTextApi", "androidx.compose.ui.text.InternalTextApi",
            "androidx.compose.runtime.InternalComposeApi", "androidx.compose.runtime.ExperimentalComposeApi",
            "org.jetbrains.skiko.ExperimentalSkikoApi", "kotlinx.coroutines.ExperimentalCoroutinesApi",
        )
    }
    sourceSets {
        commonMain {
            kotlin.srcDir(prepareComposeUiText.flatMap { it.destination.dir("commonMain") })
            dependencies {
                api("org.jetbrains.compose.ui:ui-graphics:1.11.1")
                api("org.jetbrains.compose.ui:ui-unit:1.11.1")
                api("org.jetbrains.skiko:skiko:0.144.6")
                implementation("androidx.collection:collection:1.5.0")
                implementation("org.jetbrains.compose.collection-internal:collection:1.10.0")
                implementation("org.jetbrains.compose.runtime:runtime:1.11.1")
                implementation("org.jetbrains.compose.runtime:runtime-saveable:1.11.1")
                implementation("org.jetbrains.compose.ui:ui-util:1.11.1")
                implementation("org.jetbrains.kotlinx:atomicfu:0.28.0")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
            }
        }
        val skiko = maybeCreate("skikoMain").apply {
            dependsOn(commonMain.get())
            kotlin.srcDir(prepareComposeUiText.flatMap { it.destination.dir("skikoMain") })
        }
        val nonJvm = maybeCreate("nonJvmMain").apply {
            dependsOn(skiko)
            kotlin.srcDir(prepareComposeUiText.flatMap { it.destination.dir("nonJvmMain") })
        }
        maybeCreate("webMain").apply {
            dependsOn(nonJvm)
            kotlin.srcDir(prepareComposeUiText.flatMap { it.destination.dir("webMain") })
        }
        wasmJsMain {
            kotlin.srcDir(prepareComposeUiText.flatMap { it.destination.dir("wasmJsMain") })
            dependencies { implementation("org.jetbrains.skiko:skiko-js-wasm-runtime:0.144.6") }
        }
    }
}
