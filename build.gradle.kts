@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import java.security.MessageDigest
import java.util.HexFormat
import javax.inject.Inject

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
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
tasks.withType<org.gradle.api.publish.maven.tasks.AbstractPublishToMaven>().configureEach {
    val explicitlyRequested = gradle.startParameter.taskNames.contains(":publishWasmJsPublicationToForkStagingRepository")
    doFirst {
        check(name == "publishWasmJsPublicationToForkStagingRepository") {
            "Only the Wasm leaf may be staged; use the immutable publisher for remote uploads."
        }
        check(explicitlyRequested) {
            "Stage a single explicit leaf with a project-qualified task (for ui-text, use :ui-text:publishWasmJsPublicationToForkStagingRepository)."
        }
    }
}

publishing {
    repositories {
        maven {
            name = "forkStaging"
            url = layout.buildDirectory.dir("fork-staging").get().asFile.toURI()
        }
    }
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("Compose UI Wasm — Kodex accessibility, WebGL recovery and focus repairs")
            description.set("Compose UI 1.11.1 with the pinned Kodex browser semantics, dynamic density, WebGL recovery and DOM focus repairs.")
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
    "Review the Compose UI source pin, build dependencies and compatibility patch before upgrading."
}

@CacheableTask
abstract class PrepareComposeUi : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val upstreamArchive: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val compatibilityPatch: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val webglRecoveryPatch: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val webFocusHygienePatch: RegularFileProperty

    @get:OutputDirectory
    abstract val destination: DirectoryProperty

    @get:Inject
    protected abstract val archives: ArchiveOperations

    @get:Inject
    protected abstract val fileSystem: FileSystemOperations

    private fun hash(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun applyUnifiedHunks(
        original: List<String>,
        hunkLines: List<String>,
        label: String,
    ): ByteArray {
        val result = mutableListOf<String>()
        val header = Regex("""@@ -(\d+),(\d+) \+(\d+),(\d+) @@.*""")
        var sourceIndex = 0
        var patchIndex = 0
        while (patchIndex < hunkLines.size) {
            val match = checkNotNull(header.matchEntire(hunkLines[patchIndex++])) { "Invalid $label patch hunk." }
            val (oldStart, oldCount, newStart, newCount) = match.destructured.toList().map(String::toInt)
            check(oldStart - 1 >= sourceIndex) { "Out-of-order $label patch hunk." }
            result.addAll(original.subList(sourceIndex, oldStart - 1))
            sourceIndex = oldStart - 1
            check(result.size == newStart - 1) { "Mismatched output line offset in $label patch." }
            var consumed = 0
            var produced = 0
            while (patchIndex < hunkLines.size && !hunkLines[patchIndex].startsWith("@@")) {
                val line = hunkLines[patchIndex++]
                check(line.isNotEmpty() && line[0] in " +-") { "Invalid $label patch line." }
                val content = line.drop(1)
                if (line[0] != '+') {
                    check(sourceIndex < original.size && original[sourceIndex++] == content) {
                        "$label patch context no longer matches."
                    }
                    consumed++
                }
                if (line[0] != '-') { result.add(content); produced++ }
            }
            check(consumed == oldCount && produced == newCount) { "Line count mismatch in $label patch hunk." }
        }
        result.addAll(original.subList(sourceIndex, original.size))
        return (result.joinToString("\n") + "\n").toByteArray(Charsets.UTF_8)
    }

    @TaskAction
    fun prepare() {
        val archive = upstreamArchive.get().asFile
        check(hash(archive.readBytes()) == "4f3d83e83ebdfd860eb7778daacea502035036b67735641909dce01c3b193a66") {
            "Unexpected Compose UI 1.11.1 source archive."
        }
        fileSystem.sync {
            from(archives.zipTree(archive))
            into(destination)
            include(
                "commonMain/**", "skikoMain/**", "nonJvmMain/**", "webMain/**", "wasmJsMain/**",
                "META-INF/androidx/compose/ui/ui/LICENSE.txt",
            )
        }
        check(destination.file("META-INF/androidx/compose/ui/ui/LICENSE.txt").get().asFile.isFile)

        val semanticsPatchFile = compatibilityPatch.get().asFile
        check(hash(semanticsPatchFile.readBytes()) == "ce90975d198b6a09e1633edbb0b886cdd805ca63de96038c59064a51d1013982") {
            "Unexpected semantics.patch digest."
        }
        val listenerSource = destination.file(
            "webMain/androidx/compose/ui/platform/accessibility/ComposeWebSemanticsListener.kt",
        ).get().asFile
        check(hash(listenerSource.readBytes()) == "ecce5cef68bc5d67530a4a67031c3e3efea3d55ac199bfedc5ac4460725c0384") {
            "Unexpected upstream ComposeWebSemanticsListener.kt."
        }
        val semanticsPatch = semanticsPatchFile.readLines()
        check(semanticsPatch.take(2) == listOf("--- upstream/ComposeWebSemanticsListener.kt", "+++ patched/ComposeWebSemanticsListener.kt"))
        val listenerPatched = applyUnifiedHunks(listenerSource.readLines(), semanticsPatch.drop(2), "semantics")
        check(hash(listenerPatched) == "ee47fa5d840930be2b3bc9ef30293caa774a872d930c4eb9c9a4496b667f84df") {
            "Unexpected patched ComposeWebSemanticsListener.kt."
        }
        listenerSource.writeBytes(listenerPatched)

        val windowPath = "webMain/androidx/compose/ui/window/ComposeWindowInternal.web.kt"
        val recoveredWindowSha = "8c53fd8460dd267455b6c18979b76cfff270c3d97f61b58eb3e390422b65ed05"
        applyWebPatch(
            webglRecoveryPatch.get().asFile,
            "fbb9576972af1adae40dcf145705c53d76c4d1212585592ce298bc3cd0afb601",
            windowPath to Pair(
                "a0d71a5f5435552fc218b800d6054dd82636ec97082eab702240d2acb2c0014b",
                recoveredWindowSha,
            ),
            "webMain/androidx/compose/ui/draganddrop/WebDragAndDropManager.kt" to Pair(
                "0003089006e353f35bc35c0a46ddea3705e8ebaf05db22fd84a0362b5f9d3f74",
                "dba2ca460e2562fdb3d24ca9cc35cc6ea94ff541c30615d105fedcd0b9713904",
            ),
        )
        applyWebPatch(
            webFocusHygienePatch.get().asFile,
            "741c62938f1f9ba37e9d416b75e7ec58803caca8dac587c8e95a7b297f8079cb",
            windowPath to Pair(
                recoveredWindowSha,
                "c8a8cb0dbcfefb786440c998b1a781e39ee35644189a8a5ffe379ff2b55bd339",
            ),
            "webMain/androidx/compose/ui/platform/BackingDomInput.kt" to Pair(
                "d0ff86f4dd2120d11a1405a829cce4afff39331d94a89ba3c08d15edc0b2beb9",
                "1e00f28243befb08a249f49a2b8404a6270439747d76d3193b7e3e96f022c1d2",
            ),
        )
    }

    private fun applyWebPatch(
        patch: File,
        expectedDigest: String,
        vararg targets: Pair<String, Pair<String, String>>,
    ) {
        val label = patch.name
        check(hash(patch.readBytes()) == expectedDigest) { "Unexpected $label digest." }
        val expectedTargets = mapOf(*targets)
        val lines = patch.readLines()
        val appliedTargets = mutableSetOf<String>()
        var idx = 0
        while (idx < lines.size) {
            val fromLine = lines[idx++]
            check(idx < lines.size) { "Incomplete file header in $label." }
            val toLine = lines[idx++]
            check(fromLine.startsWith("--- upstream/") && toLine.startsWith("+++ patched/")) {
                "Unexpected file header in $label: $fromLine / $toLine"
            }
            val relPath = fromLine.removePrefix("--- upstream/")
            check(toLine.removePrefix("+++ patched/") == relPath) {
                "Mismatched target path in $label: $relPath"
            }
            val (expectedOrigSha, expectedPatchedSha) = checkNotNull(expectedTargets[relPath]) {
                "Unexpected target file in $label: $relPath"
            }
            check(appliedTargets.add(relPath)) { "Duplicate target in $label: $relPath" }
            val hunkStart = idx
            while (idx < lines.size && !lines[idx].startsWith("--- upstream/")) {
                idx++
            }
            val targetFile = destination.file(relPath).get().asFile
            check(hash(targetFile.readBytes()) == expectedOrigSha) {
                "Unexpected input to $label: $relPath."
            }
            val patchedBytes = applyUnifiedHunks(targetFile.readLines(), lines.subList(hunkStart, idx), relPath)
            check(hash(patchedBytes) == expectedPatchedSha) {
                "Unexpected output from $label: $relPath."
            }
            targetFile.writeBytes(patchedBytes)
        }
        check(appliedTargets == expectedTargets.keys) {
            "$label did not patch all expected files: $appliedTargets"
        }
    }
}

val upstreamSources = configurations.create("upstreamSources") {
    isCanBeConsumed = false
    isCanBeResolved = true
    isTransitive = false
    resolutionStrategy.useGlobalDependencySubstitutionRules = false
}
dependencies {
    upstreamSources("org.jetbrains.compose.ui:ui-wasm-js:1.11.1:sources@jar")
}
val prepareComposeUi = tasks.register<PrepareComposeUi>("prepareComposeUi") {
    upstreamArchive.set(layout.file(upstreamSources.elements.map { it.single().asFile }))
    compatibilityPatch.set(layout.projectDirectory.file("semantics.patch"))
    webglRecoveryPatch.set(layout.projectDirectory.file("webgl-recovery.patch"))
    webFocusHygienePatch.set(layout.projectDirectory.file("web-focus-hygiene.patch"))
    destination.set(layout.buildDirectory.dir("generated/upstream"))
}

tasks.withType<org.gradle.api.tasks.bundling.AbstractArchiveTask>()
    .matching { it.name == "wasmJsSourcesJar" }.configureEach {
    from("LICENSE.txt") { into("META-INF/androidx/compose/ui/ui") }
    from("README.md") {
        into("META-INF/androidx/compose/ui/ui")
        rename { "KODEX-NOTICE.md" }
    }
}

plugins.withType<org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsPlugin> {
    providers.gradleProperty("kodex.nodeCommand").orNull?.let { executable ->
        extensions.configure<org.jetbrains.kotlin.gradle.targets.wasm.nodejs.WasmNodeJsEnvSpec> {
            download.set(false)
            command.set(executable)
        }
    }
}

// The UI project itself has no Maven UI component for Compose's runtime detection.
afterEvaluate {
    tasks.named("unpackSkikoWasmRuntime") {
        setOnlyIf("The compatibility module's raster tests require Skiko") { true }
    }
}

kotlin {
    wasmJs {
        browser { testTask { useKarma { useChromeHeadless() } } }
        compilerOptions { moduleName.set("org.jetbrains.compose.ui:ui") }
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
            "androidx.compose.runtime.InternalComposeApi", "androidx.compose.runtime.ExperimentalComposeApi",
            "org.jetbrains.skiko.ExperimentalSkikoApi", "kotlinx.coroutines.ExperimentalCoroutinesApi",
        )
    }
    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
        }
        commonMain {
            kotlin.srcDir(prepareComposeUi.flatMap { it.destination.dir("commonMain") })
            dependencies {
                api("androidx.annotation:annotation:1.9.1")
                api("androidx.compose.runtime:runtime-retain:1.11.2")
                api("androidx.savedstate:savedstate-compose:1.4.0")
                api("org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.9.6")
                api("org.jetbrains.compose.runtime:runtime-saveable:1.11.1")
                api("org.jetbrains.compose.runtime:runtime:1.11.1")
                api("org.jetbrains.compose.ui:ui-backhandler:1.11.1")
                api("org.jetbrains.compose.ui:ui-geometry:1.11.1")
                api("org.jetbrains.compose.ui:ui-graphics:1.11.1")
                api("org.jetbrains.compose.ui:ui-text:1.11.1")
                api("org.jetbrains.compose.ui:ui-unit:1.11.1")
                api("org.jetbrains.compose.ui:ui-util:1.11.1")
                api("org.jetbrains.skiko:skiko:0.144.6")
                api("org.jetbrains.kotlinx:kotlinx-browser:0.5.0")
                implementation("androidx.collection:collection:1.5.0")
                implementation("androidx.navigationevent:navigationevent:1.0.1")
                implementation("org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-savedstate:2.9.6")
                implementation("org.jetbrains.androidx.lifecycle:lifecycle-viewmodel:2.9.6")
                implementation("org.jetbrains.compose.annotation-internal:annotation:1.10.0")
                implementation("org.jetbrains.compose.collection-internal:collection:1.10.0")
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
                implementation("org.jetbrains.kotlinx:atomicfu:0.28.0")
            }
        }
        val skiko = maybeCreate("skikoMain").apply {
            dependsOn(commonMain.get())
            kotlin.srcDir(prepareComposeUi.flatMap { it.destination.dir("skikoMain") })
        }
        val nonJvm = maybeCreate("nonJvmMain").apply {
            dependsOn(skiko)
            kotlin.srcDir(prepareComposeUi.flatMap { it.destination.dir("nonJvmMain") })
        }
        maybeCreate("webMain").apply {
            dependsOn(nonJvm)
            kotlin.srcDir(prepareComposeUi.flatMap { it.destination.dir("webMain") })
        }
        wasmJsMain {
            kotlin.srcDir(prepareComposeUi.flatMap { it.destination.dir("wasmJsMain") })
            dependencies { implementation("org.jetbrains.skiko:skiko-js-wasm-runtime:0.144.6") }
        }
    }
}
