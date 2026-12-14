@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.gradle.api.artifacts.component.ModuleComponentIdentifier

plugins {
    kotlin("multiplatform") version "2.4.20"
    kotlin("plugin.compose") version "2.4.20"
    id("org.jetbrains.compose") version "1.11.1"
}

val pinnedUiWasmVersion = "1.11.1-kodex.f055e1ea6835"
val textForkVersion = providers.gradleProperty("forkTextVersion").orNull
val uiForkVersion = if (textForkVersion != null) {
    providers.gradleProperty("uiForkVersion").orElse(pinnedUiWasmVersion).get().also {
        check(it == pinnedUiWasmVersion) {
            "ui-text binary-probe must pair with the pinned ui-wasm-js:$pinnedUiWasmVersion leaf."
        }
    }
} else {
    providers.gradleProperty("uiForkVersion")
        .orElse(providers.gradleProperty("forkVersion"))
        .get()
}

configurations.configureEach {
    resolutionStrategy.force("org.jetbrains.compose.ui:ui-wasm-js:$uiForkVersion")
    if (textForkVersion != null) {
        resolutionStrategy.force("org.jetbrains.compose.ui:ui-text-wasm-js:$textForkVersion")
    }
}

kotlin {
    wasmJs {
        browser {
            testTask {
                useKarma {
                    useChromeHeadless()
                    useConfigDirectory(projectDir.resolve("karma.config.d"))
                }
            }
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation("org.jetbrains.compose.ui:ui:1.11.1")
            implementation("org.jetbrains.compose.ui:ui-text:1.11.1")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
        }
        wasmJsTest {
            kotlin.srcDir("../src/wasmJsTest/kotlin")
            if (textForkVersion == null) {
                kotlin.exclude("PreparedTypefaceTest.kt")
            }
            dependencies { implementation("org.jetbrains.skiko:skiko-js-wasm-runtime:0.144.6") }
        }
    }
    targets.named("wasmJs") {
        compilations.named("test") {
            val uiWasmFriendKlibs = configurations.named("wasmJsTestCompileClasspath").flatMap { config ->
                config.incoming.artifactView {
                    componentFilter { id ->
                        id is ModuleComponentIdentifier &&
                            id.group == "org.jetbrains.compose.ui" &&
                            id.module == "ui-wasm-js"
                    }
                }.files.elements
            }
            compileTaskProvider.configure {
                compilerOptions.freeCompilerArgs.add(
                    uiWasmFriendKlibs.map { locations ->
                        val klibs = locations.map { it.asFile }.filter { it.name.endsWith(".klib") }
                        val klib = klibs.singleOrNull()
                            ?: error("Expected exactly one ui-wasm-js klib on wasmJsTestCompileClasspath, found: $klibs")
                        "-Xfriend-modules=${klib.absolutePath}"
                    },
                )
            }
        }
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

val verifyBinarySelection = tasks.register("verifyBinarySelection") {
    doLast {
        val allowedForkModules = buildSet {
            add("ui-wasm-js")
            if (textForkVersion != null) add("ui-text-wasm-js")
        }
        for (name in listOf("wasmJsCompileClasspath", "wasmJsTestCompileClasspath", "wasmJsTestRuntimeClasspath")) {
            val components = configurations.getByName(name).incoming.resolutionResult.allComponents
                .mapNotNull { it.id as? ModuleComponentIdentifier }
            check(components.any {
                it.group == "org.jetbrains.compose.ui" && it.module == "ui" && it.version == "1.11.1"
            }) { "The UI root must stay official in $name." }
            check(components.any {
                it.group == "org.jetbrains.compose.ui" && it.module == "ui-text" && it.version == "1.11.1"
            }) { "The UI Text root must stay official in $name." }
            check(components.any {
                it.group == "org.jetbrains.compose.ui" && it.module == "ui-wasm-js" && it.version == uiForkVersion
            }) { "The immutable ui-wasm-js leaf ($uiForkVersion) was not selected in $name." }
            if (textForkVersion != null) {
                check(components.any {
                    it.group == "org.jetbrains.compose.ui" && it.module == "ui-text-wasm-js" && it.version == textForkVersion
                }) { "The immutable ui-text-wasm-js leaf ($textForkVersion) was not selected in $name." }
            } else {
                check(components.any {
                    it.group == "org.jetbrains.compose.ui" && it.module == "ui-text-wasm-js" && it.version == "1.11.1"
                }) { "The ui-text-wasm-js leaf must stay official when forkTextVersion is unset in $name." }
            }
            check(components.none {
                it.group == "org.jetbrains.compose.ui" &&
                    it.module !in allowedForkModules &&
                    it.version.contains("-kodex.")
            }) { "Only the selected Wasm leaves $allowedForkModules may be replaced in $name." }
            println(
                "$name: official ui:1.11.1 + ui-text:1.11.1 roots, " +
                    "ui-wasm-js:$uiForkVersion" +
                    (textForkVersion?.let { ", ui-text-wasm-js:$it" } ?: ""),
            )
        }
    }
}

tasks.named("wasmJsBrowserTest") { dependsOn(verifyBinarySelection) }
