package dev.ipf.whitenoise.android

import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Properties

/**
 * Build source-revision metadata loaded from the generated classpath resource
 * `META-INF/whitenoise-app-revision.properties`.
 *
 * Storing per-commit revision metadata as a packaged Java resource instead of a generated Kotlin
 * source file preserves identical runtime values while allowing dev CI variants to reuse Kotlin
 * compilation, Detekt, and Android Lint Gradle build-cache entries across commits (preview and
 * staging variants still embed their commit SHA in `BuildConfig.VERSION_NAME`).
 */
object AppRevision {
    internal const val RESOURCE_PATH = "META-INF/whitenoise-app-revision.properties"

    private val metadata: Properties by lazy {
        AppRevision::class.java.classLoader
            ?.getResourceAsStream(RESOURCE_PATH)
            ?.use(::loadFromStream)
            ?: Properties()
    }

    /** Short seven-character commit hash for diagnostics, or `"local"` when unset. */
    @Suppress("PropertyName")
    val SHORT_SHA: String
        get() = shortShaFrom(metadata)

    /** Full 40-character commit SHA for build identity, or empty when unset. */
    @Suppress("PropertyName")
    val FULL_SHA: String
        get() = fullShaFrom(metadata)

    /** Pull-request number for non-production preview/staging builds, or empty for production. */
    @Suppress("PropertyName")
    val SOURCE_PR: String
        get() = sourcePrFrom(metadata)

    /** Parses revision properties from UTF-8 [stream]. */
    internal fun loadFromStream(stream: InputStream): Properties =
        Properties().apply {
            InputStreamReader(stream, StandardCharsets.UTF_8).use(::load)
        }

    /** Extracts the short commit SHA from [properties], defaulting to `"local"`. */
    internal fun shortShaFrom(properties: Properties): String {
        val raw = properties.getProperty("short_sha")
        return if (raw.isNullOrEmpty()) "local" else raw
    }

    /** Extracts the full commit SHA from [properties], defaulting to empty. */
    internal fun fullShaFrom(properties: Properties): String = properties.getProperty("full_sha").orEmpty()

    /** Extracts the source PR number from [properties], defaulting to empty. */
    internal fun sourcePrFrom(properties: Properties): String = properties.getProperty("source_pr").orEmpty()
}
