import org.gradle.authentication.http.BasicAuthentication

pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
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

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_PROJECT)
    repositories {
        exclusiveContent {
            forRepository { maven { url = uri("../build/verified-maven") } }
            filter {
                if (textForkVersion != null) {
                    includeVersion("org.jetbrains.compose.ui", "ui-text-wasm-js", textForkVersion)
                } else {
                    includeVersion("org.jetbrains.compose.ui", "ui-wasm-js", uiForkVersion)
                }
            }
        }
        if (textForkVersion != null) {
            exclusiveContent {
                forRepository {
                    maven {
                        name = "kodexForkPackages"
                        url = uri("https://maven.pkg.github.com/Stream29/Kodex")
                        credentials {
                            username = providers.gradleProperty("gpr.user")
                                .orElse(providers.environmentVariable("GITHUB_ACTOR")).orNull
                            password = providers.gradleProperty("gpr.key")
                                .orElse(providers.environmentVariable("GITHUB_TOKEN")).orNull
                        }
                        authentication {
                            create<BasicAuthentication>("basic")
                        }
                    }
                }
                filter {
                    includeVersion("org.jetbrains.compose.ui", "ui-wasm-js", pinnedUiWasmVersion)
                }
            }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "compose-ui-binary-probe"
