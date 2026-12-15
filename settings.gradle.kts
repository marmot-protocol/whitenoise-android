pluginManagement {
    repositories {
        // Only the Plugin Portal publishes these two plugins. Without this route, every cold build first asks both
        // Maven Central copies for them. When Central rate-limits the runner, the six 429 retries from gradle.properties
        // run out and Gradle reports the plugin "not found", although the portal would have served it.
        exclusiveContent {
            forRepository { gradlePluginPortal() }
            filter {
                includeModule(
                    "org.gradle.toolchains.foojay-resolver-convention",
                    "org.gradle.toolchains.foojay-resolver-convention.gradle.plugin",
                )
                includeModule("org.gradle.toolchains", "foojay-resolver")
                includeModule("org.jlleitschuh.gradle.ktlint", "org.jlleitschuh.gradle.ktlint.gradle.plugin")
                includeModule("org.jlleitschuh.gradle", "ktlint-gradle")
            }
        }
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        // Google's byte-for-byte copy of Maven Central, tried first. Shared CI runners hit Central's per-address
        // limit whenever an artifact is not cached yet — HTTP 429, then 403 — and the build fails. Strict checksum
        // verification covers every repository, and Central stays the fallback for anything not yet synced.
        // Skip Central for the ktlint marker and implementation published through the Gradle Plugin Portal.
        val ktlintPortalModules =
            mapOf(
                "org.jlleitschuh.gradle.ktlint" to "org.jlleitschuh.gradle.ktlint.gradle.plugin",
                "org.jlleitschuh.gradle" to "ktlint-gradle",
            )
        maven("https://maven-central.storage-download.googleapis.com/maven2/") {
            name = "GoogleMavenCentralMirror"
            content { ktlintPortalModules.forEach { (group, module) -> excludeModule(group, module) } }
        }
        mavenCentral {
            content { ktlintPortalModules.forEach { (group, module) -> excludeModule(group, module) } }
        }
        gradlePluginPortal {
            content {
                // These portal markers differ from the reviewed Maven Central POMs.
                excludeModule("dev.detekt", "dev.detekt.gradle.plugin")
                excludeModule("org.jetbrains.kotlin.jvm", "org.jetbrains.kotlin.jvm.gradle.plugin")
                excludeModule("org.jetbrains.kotlin.plugin.compose", "org.jetbrains.kotlin.plugin.compose.gradle.plugin")
                excludeModule("org.jetbrains.kotlinx.kover", "org.jetbrains.kotlinx.kover.gradle.plugin")
            }
        }
    }
}
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // The same Maven Central copy as for plugins above, tried before Central itself.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "GoogleMavenCentralMirror" }
        mavenCentral()
    }
}

rootProject.name = "whitenoise-android"
include(":app")
include(":benchmark")
include(":cryptoBenchmark")
include(":fuzz")

// Install before project evaluation so plugin and tool classpaths receive the same floors.
apply(from = "gradle/dependency-inputs.settings.gradle")
apply(from = "gradle/dependency-security.settings.gradle")
