import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.attributes.ProductFlavorAttr
import com.android.build.api.variant.HostTestBuilder
import dev.detekt.gradle.Detekt
import dev.detekt.gradle.DetektCreateBaselineTask
import groovy.json.JsonSlurper
import kotlinx.kover.gradle.plugin.dsl.AggregationType
import kotlinx.kover.gradle.plugin.dsl.CoverageUnit
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.testing.Test
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault
import org.jlleitschuh.gradle.ktlint.KtlintExtension
import java.io.File
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Properties
import javax.inject.Inject

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.androidx.baselineprofile)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ktlint) apply false
    alias(libs.plugins.detekt)
    alias(libs.plugins.roborazzi)
    alias(libs.plugins.kover)
}

// Generate the same raw-resource contract from reviewed local attribution inputs.
apply(from = rootProject.file("gradle/local-notices.gradle"))

// Let Android compile the app while it installs an APK. An applied script cannot import AGP types.
extra["mergedAssetsArtifact"] = SingleArtifact.ASSETS
apply(from = rootProject.file("gradle/install-profile.gradle"))
apply(from = rootProject.file("gradle/screen-classes.gradle"))

// Dev, preview, and explicitly unsigned reproducible builds remain usable
// without Firebase credentials. Production packaging is guarded below so a
// signed shipping artifact cannot silently omit native-push resources.
val googleServicesConfigFile = file("google-services.json")
if (googleServicesConfigFile.exists()) {
    apply(plugin = "com.google.gms.google-services")
}

val localProperties =
    Properties().apply {
        val file = rootProject.file("local.properties")
        if (file.exists()) file.inputStream().use { load(it) }
    }

val marmotKitVersionProperties =
    Properties().apply {
        val file = project.file("src/main/marmotkit/MARMOT_VERSION")
        if (file.exists()) file.inputStream().use { load(it) }
    }

fun requiredMarmotKitProperty(key: String): String =
    marmotKitVersionProperties.getProperty(key)
        ?: throw GradleException("Missing MarmotKit lock property '$key'")

val marmotKitArtifactSha = requiredMarmotKitProperty("artifact-sha256")
val marmotKitArchiveRoot = requiredMarmotKitProperty("archive-root")
val marmotKitCacheRoot =
    providers
        .gradleProperty("whitenoise.marmotkit.cacheDir")
        .orNull
        ?.let(rootProject::file)
        ?: providers
            .environmentVariable("WHITENOISE_MARMOTKIT_CACHE_DIR")
            .orNull
            ?.let(rootProject::file)
        ?: gradle.gradleUserHomeDir.resolve("caches/whitenoise/marmotkit")
val marmotKitPreparedDir = marmotKitCacheRoot.resolve(marmotKitArtifactSha).resolve(marmotKitArchiveRoot)
// The isolated native tests consume the same checksum-verified artifact location.
extra["marmotKitPreparedDir"] = marmotKitPreparedDir
val marmotKitArtifactOverride =
    providers
        .gradleProperty("whitenoise.marmotkit.artifactFile")
        .orNull
        ?.let(rootProject::file)
        ?: providers
            .environmentVariable("WHITENOISE_MARMOTKIT_ARTIFACT_FILE")
            .orNull
            ?.let(rootProject::file)
val marmotKitPreparationLauncher =
    if (System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
        listOf(
            "powershell.exe",
            "-NoProfile",
            "-ExecutionPolicy",
            "Bypass",
            "-File",
            rootProject.file("scripts/prepare-marmotkit-artifact.ps1").absolutePath,
        )
    } else {
        listOf(rootProject.file("scripts/prepare-marmotkit-artifact.sh").absolutePath)
    }

val prepareMarmotKitArtifact =
    tasks.register<Exec>("prepareMarmotKitArtifact") {
        group = "build setup"
        description = "Download and verify the immutable MarmotKit Android artifact"
        inputs.file(project.file("src/main/marmotkit/MARMOT_VERSION"))
        inputs.file(rootProject.file("scripts/prepare_marmotkit_artifact.py"))
        inputs.file(rootProject.file("scripts/prepare-marmotkit-artifact.sh"))
        inputs.file(rootProject.file("scripts/prepare-marmotkit-artifact.ps1"))
        outputs.dir(marmotKitPreparedDir)
        marmotKitArtifactOverride?.let(inputs::file)
        environment("PYTHONDONTWRITEBYTECODE", "1")
        commandLine(*marmotKitPreparationLauncher.toTypedArray())
        args(
            rootProject.file("scripts/prepare_marmotkit_artifact.py"),
            "--lock",
            project.file("src/main/marmotkit/MARMOT_VERSION"),
            "--cache-root",
            marmotKitCacheRoot,
        )
        marmotKitArtifactOverride?.let { args("--artifact", it) }
        if (gradle.startParameter.isOffline) args("--offline")
    }
// Native codec code is linked only into the isolated media worker. Compilation is
// attached to native packaging; Kotlin tooling and unit-only work do not build codecs.
val supportedMediaDecoderAbis = listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
val mediaDecoderAbis =
    providers
        .gradleProperty("android.injected.build.abi")
        .orNull
        ?.split(",")
        ?.map(String::trim)
        ?.filter { it in supportedMediaDecoderAbis }
        ?.distinct()
        ?.takeIf { it.isNotEmpty() }
        ?: supportedMediaDecoderAbis
val mediaDecoderAbiArguments = mediaDecoderAbis.flatMap { listOf("--abi", it) }
val mediaDecoderCacheKey =
    providers
        .exec {
            commandLine(
                marmotKitPreparationLauncher +
                    listOf(rootProject.file("scripts/prepare_media_decoder.py").absolutePath, "--cache-key") +
                    mediaDecoderAbiArguments,
            )
        }.standardOutput.asText
        .get()
        .trim()
check(mediaDecoderCacheKey.matches(Regex("[a-f0-9]{64}"))) { "Invalid media decoder cache identity" }
val mediaDecoderPreparedDir =
    gradle.gradleUserHomeDir.resolve("caches/whitenoise/media-decoder/$mediaDecoderCacheKey")

@DisableCachingByDefault(because = "The preparer verifies every cached binary against its manifest before reuse.")
abstract class PrepareNativeMediaDecoder
    @Inject
    constructor(
        private val execOperations: ExecOperations,
    ) : DefaultTask() {
        @get:InputDirectory
        @get:PathSensitive(PathSensitivity.RELATIVE)
        abstract val sourceDir: DirectoryProperty

        @get:InputFile
        @get:PathSensitive(PathSensitivity.NONE)
        abstract val preparerScript: RegularFileProperty

        @get:Input
        abstract val abiSelection: ListProperty<String>

        @get:Input
        abstract val launcher: ListProperty<String>

        @get:Input
        abstract val abiArguments: ListProperty<String>

        @get:Optional
        @get:Input
        abstract val ndkDirectoryPath: Property<String>

        @get:Internal
        abstract val preparedOutputDir: DirectoryProperty

        @get:OutputDirectory
        abstract val jniLibsOutputDir: DirectoryProperty

        @TaskAction
        fun prepare() {
            val ndkArguments =
                ndkDirectoryPath.orNull?.let { listOf("--ndk", it) } ?: emptyList()
            execOperations.exec {
                environment("PYTHONDONTWRITEBYTECODE", "1")
                commandLine(
                    launcher.get() +
                        listOf(
                            preparerScript.get().asFile.absolutePath,
                            "--output",
                            preparedOutputDir.get().asFile.absolutePath,
                            "--jobs",
                            "2",
                        ) + ndkArguments + abiArguments.get(),
                )
            }
        }
    }

val prepareNativeMediaDecoder =
    tasks.register<PrepareNativeMediaDecoder>("prepareNativeMediaDecoder") {
        group = "build setup"
        description = "Prepare verified software codecs for the permissionless media worker"
        sourceDir.set(rootProject.file("native/media-decoder"))
        preparerScript.set(rootProject.file("scripts/prepare_media_decoder.py"))
        abiSelection.set(mediaDecoderAbis)
        launcher.set(marmotKitPreparationLauncher)
        abiArguments.set(mediaDecoderAbiArguments)
        if (!System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) {
            ndkDirectoryPath.set(androidComponents.sdkComponents.ndkDirectory.map { it.asFile.absolutePath })
        }
        preparedOutputDir.set(mediaDecoderPreparedDir)
        jniLibsOutputDir.set(mediaDecoderPreparedDir.resolve("jniLibs"))
        // The preparer verifies every cached binary against its manifest before reuse.
        outputs.upToDateWhen { false }
    }
tasks.configureEach {
    if (name.startsWith("merge") && (name.endsWith("NativeLibs") || name.endsWith("JniLibFolders"))) {
        dependsOn(prepareNativeMediaDecoder)
    }
}

val stageMarmotKitApiSignature =
    tasks.register<Sync>("stageMarmotKitApiSignature") {
        group = "verification"
        description = "Stage the inspectable MarmotKit API signature for review and CI"
        dependsOn(prepareMarmotKitArtifact)
        from(marmotKitPreparedDir.resolve("marmotkit-api-signature.txt"))
        from(marmotKitPreparedDir.resolve("native-provenance.json"))
        into(layout.buildDirectory.dir("reports/marmotkit"))
    }

fun signingProperty(vararg keys: String): String? =
    keys
        .asSequence()
        .mapNotNull { key -> localProperties.getProperty(key) ?: System.getenv(key) }
        .firstOrNull()

// Values resolved here are compiled verbatim into BuildConfig and are trivially
// recoverable from any shipped or CI-archived APK — R8 cannot hide a string
// constant. Never provision long-lived or privileged secrets through these keys.
// The *_AUTH_TOKEN fields must only ever carry ingest-only, low-privilege,
// rotatable tokens (or stay empty, which makes telemetry/audit no-op). The
// service-side hardening for this constraint is tracked in #224.
fun runtimeConfigProperty(
    keys: List<String>,
    defaultValue: String = "",
): String =
    keys
        .asSequence()
        .mapNotNull { key -> localProperties.getProperty(key) ?: System.getenv(key) }
        .firstOrNull()
        ?: defaultValue

fun runtimeConfigProperty(
    key: String,
    defaultValue: String = "",
): String = runtimeConfigProperty(listOf(key), defaultValue)

fun String.asBuildConfigString(): String = "\"" + replace("\\", "\\\\").replace("\"", "\\\"") + "\""

// Release metrics and v5 audit credentials are shared. Development may use its
// own metrics token; push identities stay flavor-specific. Preview receives none.
fun environmentRuntimeConfigProperty(
    environment: String,
    suffix: String,
    defaultValue: String = "",
    includeGlobalFallbacks: Boolean = false,
    extraKeys: List<String> = emptyList(),
): String {
    val environmentPrefix = environment.uppercase()
    val keys =
        buildList {
            add("WHITENOISE_${environmentPrefix}_$suffix")
            if (includeGlobalFallbacks) {
                add("WHITENOISE_$suffix")
            }
            addAll(extraKeys)
        }
    return runtimeConfigProperty(keys, defaultValue)
}

data class ReleaseSigning(
    val keystorePath: String?,
    val keystorePassword: String?,
    val keyAlias: String?,
    val keyPassword: String?,
)

fun ReleaseSigning.isConfigured(): Boolean =
    !keystorePath.isNullOrBlank() &&
        !keystorePassword.isNullOrBlank() &&
        !keyAlias.isNullOrBlank() &&
        !keyPassword.isNullOrBlank() &&
        file(keystorePath!!).exists()

val directProductionReleaseSigning =
    ReleaseSigning(
        keystorePath =
            signingProperty(
                "WHITENOISE_PRODUCTION_KEYSTORE_PATH",
                "WHITENOISE_KEYSTORE_PATH",
            ),
        keystorePassword =
            signingProperty(
                "WHITENOISE_PRODUCTION_KEYSTORE_PASSWORD",
                "WHITENOISE_KEYSTORE_PASSWORD",
            ),
        keyAlias =
            signingProperty(
                "WHITENOISE_PRODUCTION_KEY_ALIAS",
                "WHITENOISE_KEY_ALIAS",
            ),
        keyPassword =
            signingProperty(
                "WHITENOISE_PRODUCTION_KEY_PASSWORD",
                "WHITENOISE_KEY_PASSWORD",
            ),
    )
val playUploadSigning =
    ReleaseSigning(
        keystorePath = signingProperty("WHITENOISE_PLAY_UPLOAD_KEYSTORE_PATH"),
        keystorePassword =
            signingProperty(
                "WHITENOISE_PLAY_UPLOAD_KEYSTORE_PASSWORD",
                "WHITENOISE_PRODUCTION_KEYSTORE_PASSWORD",
                "WHITENOISE_KEYSTORE_PASSWORD",
            ),
        keyAlias = signingProperty("WHITENOISE_PLAY_UPLOAD_KEY_ALIAS"),
        keyPassword =
            signingProperty(
                "WHITENOISE_PLAY_UPLOAD_KEY_PASSWORD",
                "WHITENOISE_PRODUCTION_KEY_PASSWORD",
                "WHITENOISE_KEY_PASSWORD",
            ),
    )
// AGP's APK split setting is global. Explicit bundle mode isolates the Play
// variant and upload key without depending on Gradle task-name abbreviations.
val productionPlayBundleBuild =
    providers
        .gradleProperty("whitenoise.playBundle")
        .map { value ->
            require(value == "true" || value == "false") { "whitenoise.playBundle must be true or false" }
            value.toBoolean()
        }.getOrElse(false)
val productionReleaseSigning =
    if (productionPlayBundleBuild) playUploadSigning else directProductionReleaseSigning
val stagingReleaseSigning =
    ReleaseSigning(
        keystorePath = signingProperty("WHITENOISE_STAGING_KEYSTORE_PATH"),
        keystorePassword = signingProperty("WHITENOISE_STAGING_KEYSTORE_PASSWORD"),
        keyAlias = signingProperty("WHITENOISE_STAGING_KEY_ALIAS"),
        keyPassword = signingProperty("WHITENOISE_STAGING_KEY_PASSWORD"),
    )
val hasProductionReleaseSigning = productionReleaseSigning.isConfigured()
val hasStagingReleaseSigning = stagingReleaseSigning.isConfigured()

// Escape hatch for the unsigned-release guard below. Off by default: a release
// build without signing must fail rather than emit an uninstallable artifact.
val allowUnsignedRelease =
    runtimeConfigProperty("WHITENOISE_ALLOW_UNSIGNED_RELEASE", "false")
        .equals("true", ignoreCase = true)
val allowUnconfiguredProductionFirebaseForReleaseRuntimeTest =
    providers
        .gradleProperty("whitenoise.allowUnconfiguredProductionFirebaseForReleaseRuntimeTest")
        .map(String::toBooleanStrict)
        .getOrElse(false)
val productionPushServerPubkeyHex =
    environmentRuntimeConfigProperty(
        environment = "production",
        suffix = "PUSH_SERVER_PUBKEY_HEX",
        includeGlobalFallbacks = true,
    )
val productionPushServerKemPublicKeyHex =
    environmentRuntimeConfigProperty(
        environment = "production",
        suffix = "PUSH_SERVER_KEM_PUBLIC_KEY_HEX",
        includeGlobalFallbacks = true,
    )
val productionPushRelayHint =
    runtimeConfigProperty("WHITENOISE_PUSH_RELAY_HINT", "wss://relay.eu.whitenoise.chat")

// PR preview inputs. The default "stable" channel deliberately keeps one
// applicationId so every PR preview updates the same app and retains its data.
// The "isolated" channel remains buildable (opt-in via include_isolated) for
// side-by-side installs or a clean data directory, but PR preview CI no longer
// signs, publishes or links it by default. Stable is signed later by a privileged,
// base-branch-only workflow; Gradle never receives the preview signing key.
val prNumber: String? = System.getenv("PR_NUMBER")?.takeIf { it.isNotBlank() }
val prPreviewChannel: String? = System.getenv("PR_PREVIEW_CHANNEL")?.takeIf { it.isNotBlank() }
// The isolated preview's real-relay AndroidTest runs only on an explicit CI invocation.
val previewE2eTestBuild = providers.gradleProperty("whitenoise.previewE2eTestBuild").map(String::toBoolean).getOrElse(false)
val previewProviderMatrixBuild =
    providers.gradleProperty("whitenoise.previewProviderMatrixBuild").map(String::toBoolean).getOrElse(false)
// Android accepts an update whose versionCode equals the installed version.
// A fixed preview-only code therefore lets a tester move between any two PR
// builds without uninstalling and losing the preview app's data.
val prPreviewVersionCode = 2_000_000_000
val startupDiagnosticsRequested = providers.gradleProperty("startupDiagnostics").orNull == "true"

val buildFullSha =
    (System.getenv("PREVIEW_HEAD_SHA") ?: System.getenv("GITHUB_SHA") ?: System.getenv("GIT_COMMIT"))
        ?.takeIf { it.matches(Regex("[0-9a-fA-F]{40}")) }
        .orEmpty()
val appSourcePr =
    (System.getenv("APP_SOURCE_PR") ?: prNumber)?.takeIf { it.matches(Regex("[1-9][0-9]*")) }.orEmpty()

val buildShortSha =
    System.getenv("PREVIEW_HEAD_SHA")?.take(7)
        ?: System.getenv("GITHUB_SHA")?.take(7)
        ?: System.getenv("GIT_COMMIT")?.take(7)
        ?: "local"

android {
    namespace = "dev.ipf.whitenoise.android"

    // android-ci lints production sources on PRs, the merge queue and master pushes, and the
    // daily scheduled run lints test sources too. Unset locally, so a local lint covers both.
    lint {
        ignoreTestSources =
            providers.gradleProperty("whitenoise.lintMainSourcesOnly").map { it == "true" }.getOrElse(false)
    }
    ndkVersion = "29.0.14206865"
    compileSdk {
        version =
            release(37) {
                minorApiLevel = 1
            }
    }

    defaultConfig {
        applicationId = "dev.ipf.whitenoise.android"
        minSdk = 30
        targetSdk = 36
        versionCode = 32
        versionName = "2026.12.21"
        manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher"
        manifestPlaceholders["appRoundIcon"] = "@mipmap/ic_launcher_round"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // GIPHY issues platform-specific keys for direct requests from shipped clients.
        buildConfigField("String", "WHITENOISE_GIPHY_API_KEY", runtimeConfigProperty("GIPHY_API_KEY_WN_ANDROID").asBuildConfigString())
        buildConfigField("boolean", "ENABLE_PERFORMANCE_TEST_SELECTORS", "false")
        buildConfigField("boolean", "WHITENOISE_AUDIT_RUNTIME_REQUIRED", "false")
        buildConfigField("String", "WHITENOISE_AUDIT_DATA_MODE", "".asBuildConfigString())
        // Production release must resolve the local WNPerf facility to a
        // compile-time false constant. Non-production flavors and debug builds
        // override this below; runtime collection still requires explicit opt-in.
        buildConfigField("boolean", "ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS", "false")
        buildConfigField("boolean", "STARTUP_DIAGNOSTICS_ENABLED", "false")
        buildConfigField("String", "MARMOT_SOURCE_SHA", requiredMarmotKitProperty("mdk-sha").asBuildConfigString())
        // The White Noise team's staging reports key, which every environment but production reports to. Production
        // overrides it below, so test reports never reach the production moderation queue.
        buildConfigField(
            "String",
            "WHITENOISE_MODERATION_REPORT_PUBKEY",
            "npub1vnlg8lzm48f3awy0lqqhff66rzaxxyqf85twvyrnj6ycjtfy47rsk52fml".asBuildConfigString(),
        )
        buildConfigField(
            "String",
            "MDK_SHORT_SHA",
            (marmotKitVersionProperties.getProperty("mdk-short-sha") ?: "unknown").asBuildConfigString(),
        )
    }

    flavorDimensions += "environment"
    flavorDimensions += "distribution"

    signingConfigs {
        if (hasProductionReleaseSigning) {
            create("productionRelease") {
                storeFile = file(productionReleaseSigning.keystorePath!!)
                storePassword = productionReleaseSigning.keystorePassword
                keyAlias = productionReleaseSigning.keyAlias
                keyPassword = productionReleaseSigning.keyPassword
            }
        }
        if (hasStagingReleaseSigning) {
            create("stagingRelease") {
                storeFile = file(stagingReleaseSigning.keystorePath!!)
                storePassword = stagingReleaseSigning.keystorePassword
                keyAlias = stagingReleaseSigning.keyAlias
                keyPassword = stagingReleaseSigning.keyPassword
            }
        }
    }

    productFlavors {
        create("dev") {
            dimension = "environment"
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            buildConfigField("boolean", "STARTUP_DIAGNOSTICS_ENABLED", startupDiagnosticsRequested.toString())
            manifestPlaceholders["appName"] = "White Noise Dev"
            manifestPlaceholders["deepLinkScheme"] = "whitenoise-dev"
            buildConfigField("String", "WHITENOISE_DEEP_LINK_SCHEME", "whitenoise-dev".asBuildConfigString())
            buildConfigField(
                "String",
                "WHITENOISE_OTLP_ENDPOINT",
                runtimeConfigProperty("WHITENOISE_OTLP_ENDPOINT").asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_OTLP_AUTH_TOKEN",
                environmentRuntimeConfigProperty(
                    environment = "dev",
                    suffix = "OTLP_AUTH_TOKEN",
                    extraKeys = listOf("OTLP_TOKEN_WHITENOISE_ANDROID_DEV"),
                ).asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_AUDIT_OTLP_ENDPOINT",
                environmentRuntimeConfigProperty("dev", "AUDIT_OTLP_ENDPOINT").asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_AUDIT_OTLP_AUTH_TOKEN",
                environmentRuntimeConfigProperty("dev", "AUDIT_OTLP_AUTH_TOKEN").asBuildConfigString(),
            )
            buildConfigField("String", "WHITENOISE_DEPLOYMENT_ENVIRONMENT", "dev".asBuildConfigString())
            buildConfigField("boolean", "ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS", "true")
            // Compatibility metadata required by MarmotKit. Tenant routing is
            // selected by the OTLP bearer token, not this fixed resource value.
            buildConfigField(
                "String",
                "WHITENOISE_TELEMETRY_TENANT",
                "whitenoise-android-dev".asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_PUSH_SERVER_PUBKEY_HEX",
                environmentRuntimeConfigProperty("dev", "PUSH_SERVER_PUBKEY_HEX").asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_PUSH_SERVER_KEM_PUBLIC_KEY_HEX",
                environmentRuntimeConfigProperty("dev", "PUSH_SERVER_KEM_PUBLIC_KEY_HEX").asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_PUSH_RELAY_HINT",
                environmentRuntimeConfigProperty("dev", "PUSH_RELAY_HINT").asBuildConfigString(),
            )
        }

        create("preview") {
            dimension = "environment"
            val previewIdentity = prNumber ?: "local"
            val previewChannel = prPreviewChannel ?: "stable"
            manifestPlaceholders["appIcon"] = "@mipmap/ic_launcher_preview"
            manifestPlaceholders["appRoundIcon"] = "@mipmap/ic_launcher_preview"
            manifestPlaceholders["deepLinkScheme"] = "whitenoise-preview"
            buildConfigField("String", "WHITENOISE_DEEP_LINK_SCHEME", "whitenoise-preview".asBuildConfigString())
            buildConfigField("String", "WHITENOISE_OTLP_ENDPOINT", "".asBuildConfigString())
            buildConfigField("String", "WHITENOISE_OTLP_AUTH_TOKEN", "".asBuildConfigString())
            buildConfigField("String", "WHITENOISE_AUDIT_OTLP_ENDPOINT", "".asBuildConfigString())
            buildConfigField("String", "WHITENOISE_AUDIT_OTLP_AUTH_TOKEN", "".asBuildConfigString())
            buildConfigField("String", "WHITENOISE_DEPLOYMENT_ENVIRONMENT", "preview".asBuildConfigString())
            buildConfigField("boolean", "ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS", "true")
            buildConfigField("String", "WHITENOISE_TELEMETRY_TENANT", "whitenoise-android-preview".asBuildConfigString())
            buildConfigField("String", "WHITENOISE_PUSH_SERVER_PUBKEY_HEX", "".asBuildConfigString())
            buildConfigField("String", "WHITENOISE_PUSH_SERVER_KEM_PUBLIC_KEY_HEX", "".asBuildConfigString())
            buildConfigField("String", "WHITENOISE_PUSH_RELAY_HINT", "".asBuildConfigString())
            versionCode = prPreviewVersionCode
            when (previewChannel) {
                "stable" -> {
                    applicationIdSuffix = ".preview"
                    versionNameSuffix = "-preview-pr$previewIdentity-$buildShortSha"
                    manifestPlaceholders["appName"] = "White Noise PR"
                }
                "isolated" -> {
                    applicationIdSuffix = ".preview.pr$previewIdentity"
                    versionNameSuffix = "-preview-pr$previewIdentity-$buildShortSha-isolated"
                    manifestPlaceholders["appName"] = "PR $previewIdentity Isolated"
                    val isolatedDeepLinkScheme = "whitenoise-preview-pr$previewIdentity"
                    manifestPlaceholders["deepLinkScheme"] = isolatedDeepLinkScheme
                    buildConfigField(
                        "String",
                        "WHITENOISE_DEEP_LINK_SCHEME",
                        isolatedDeepLinkScheme.asBuildConfigString(),
                    )
                }
                else -> error("PR_PREVIEW_CHANNEL must be 'stable' or 'isolated'")
            }
        }

        create("production") {
            dimension = "environment"
            if (hasProductionReleaseSigning) {
                signingConfig = signingConfigs.getByName("productionRelease")
            }
            manifestPlaceholders["appName"] = "White Noise"
            manifestPlaceholders["deepLinkScheme"] = "whitenoise"
            buildConfigField("String", "WHITENOISE_DEEP_LINK_SCHEME", "whitenoise".asBuildConfigString())

            buildConfigField(
                "String",
                "WHITENOISE_OTLP_ENDPOINT",
                runtimeConfigProperty("WHITENOISE_OTLP_ENDPOINT", "https://otlp.whitenoise.chat/v1/metrics")
                    .asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_OTLP_AUTH_TOKEN",
                runtimeConfigProperty("WHITENOISE_OTLP_AUTH_TOKEN").asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_AUDIT_OTLP_ENDPOINT",
                runtimeConfigProperty("WHITENOISE_AUDIT_OTLP_ENDPOINT", "https://otlp.whitenoise.chat/v1/logs")
                    .asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_AUDIT_OTLP_AUTH_TOKEN",
                runtimeConfigProperty("WHITENOISE_AUDIT_OTLP_AUTH_TOKEN").asBuildConfigString(),
            )
            buildConfigField("String", "WHITENOISE_DEPLOYMENT_ENVIRONMENT", "production".asBuildConfigString())
            buildConfigField(
                "String",
                "WHITENOISE_MODERATION_REPORT_PUBKEY",
                "npub1cwlgauttl8fr3va4gy0sawq62sjt8hrz4wc200pvkrz6fjdj7tlseeq8rl".asBuildConfigString(),
            )
            // MarmotKit requires a tenant resource value; deploymentEnvironment
            // carries the actual flavor for the shared metrics token.
            buildConfigField(
                "String",
                "WHITENOISE_TELEMETRY_TENANT",
                "whitenoise-android".asBuildConfigString(),
            )
            // Push gateway configuration. The pubkey identifies the MIP-05 push
            // server that takes FCM tokens, encrypts notifications, and hands them
            // to the shared relay hint below for delivery. The pubkey is
            // provisioned per environment via local.properties (or the environment). The
            // production packaging guard rejects missing or malformed values.
            buildConfigField(
                "String",
                "WHITENOISE_PUSH_SERVER_PUBKEY_HEX",
                productionPushServerPubkeyHex.asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_PUSH_SERVER_KEM_PUBLIC_KEY_HEX",
                productionPushServerKemPublicKeyHex.asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_PUSH_RELAY_HINT",
                productionPushRelayHint.asBuildConfigString(),
            )
        }

        create("staging") {
            dimension = "environment"
            applicationIdSuffix = ".staging"
            // Every develop push produces a staging APK. Keep the production
            // release version stable while making the installed staging build
            // identifiable from Settings and Android package metadata.
            versionNameSuffix = "-staging-$buildShortSha" + if (startupDiagnosticsRequested) "-startup-diagnostics" else ""
            buildConfigField("boolean", "STARTUP_DIAGNOSTICS_ENABLED", startupDiagnosticsRequested.toString())
            if (hasStagingReleaseSigning) {
                signingConfig = signingConfigs.getByName("stagingRelease")
            }
            manifestPlaceholders["appName"] = "White Noise Staging"
            manifestPlaceholders["deepLinkScheme"] = "whitenoise-staging"
            buildConfigField("String", "WHITENOISE_DEEP_LINK_SCHEME", "whitenoise-staging".asBuildConfigString())
            buildConfigField(
                "String",
                "WHITENOISE_OTLP_ENDPOINT",
                runtimeConfigProperty("WHITENOISE_OTLP_ENDPOINT", "https://otlp.whitenoise.chat/v1/metrics")
                    .asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_OTLP_AUTH_TOKEN",
                runtimeConfigProperty("WHITENOISE_OTLP_AUTH_TOKEN").asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_AUDIT_OTLP_ENDPOINT",
                runtimeConfigProperty("WHITENOISE_AUDIT_OTLP_ENDPOINT", "https://otlp.whitenoise.chat/v1/logs")
                    .asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_AUDIT_OTLP_AUTH_TOKEN",
                runtimeConfigProperty("WHITENOISE_AUDIT_OTLP_AUTH_TOKEN").asBuildConfigString(),
            )
            buildConfigField(
                "boolean",
                "WHITENOISE_AUDIT_RUNTIME_REQUIRED",
                (runtimeConfigProperty("WHITENOISE_AUDIT_RUNTIME_REQUIRED") == "true").toString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_AUDIT_DATA_MODE",
                runtimeConfigProperty("WHITENOISE_AUDIT_DATA_MODE").asBuildConfigString(),
            )
            buildConfigField("String", "WHITENOISE_DEPLOYMENT_ENVIRONMENT", "staging".asBuildConfigString())
            buildConfigField("boolean", "ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS", "true")
            // MarmotKit requires a tenant resource value; deploymentEnvironment
            // carries the actual flavor for the shared metrics token.
            buildConfigField(
                "String",
                "WHITENOISE_TELEMETRY_TENANT",
                "whitenoise-android".asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_PUSH_SERVER_PUBKEY_HEX",
                environmentRuntimeConfigProperty("staging", "PUSH_SERVER_PUBKEY_HEX").asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_PUSH_SERVER_KEM_PUBLIC_KEY_HEX",
                environmentRuntimeConfigProperty("staging", "PUSH_SERVER_KEM_PUBLIC_KEY_HEX").asBuildConfigString(),
            )
            buildConfigField(
                "String",
                "WHITENOISE_PUSH_RELAY_HINT",
                runtimeConfigProperty("WHITENOISE_PUSH_RELAY_HINT").asBuildConfigString(),
            )
        }

        // Each environment has its own product destination/key; previews receive neither.
        listOf("dev", "preview", "staging", "production").forEach { environment ->
            named(environment) {
                listOf("PRODUCT_EVENTS_ENDPOINT", "PRODUCT_APP_KEY", "PRODUCT_OPERATOR").forEach { suffix ->
                    buildConfigField(
                        "String",
                        "WHITENOISE_$suffix",
                        (if (environment == "preview") "" else environmentRuntimeConfigProperty(environment, suffix))
                            .asBuildConfigString(),
                    )
                }
            }
        }

        // Distribution channel, orthogonal to environment — zapstore enables the
        // verified direct-APK self-updater (installer source set + Zapstore
        // manifest permissions), play omits it and routes updates to the listing.
        create("zapstore") {
            dimension = "distribution"
            buildConfigField("boolean", "SELF_UPDATE_ENABLED", "true")
        }
        create("play") {
            dimension = "distribution"
            buildConfigField("boolean", "SELF_UPDATE_ENABLED", "false")
        }
    }

    buildTypes {
        debug {
            // Debug builds keep each flavor's applicationId so the local
            // google-services.json clients still match. Use the staging release
            // APK for side-by-side device use.
            versionNameSuffix = "-debug"
            buildConfigField("boolean", "ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS", "true")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Never fall back to the debug keystore: the Android debug key is
            // public, so a release APK signed with it is trivially forgeable.
            // When signing is absent, the release packaging tasks fail (see the
            // guard below) instead of producing an unsigned artifact.
        }
        // Created by the Baseline Profile plugin from `release`. Keep both
        // performance-only variants installable without weakening the signing
        // contract of a production or staging release APK. They intentionally
        // reuse the dev package so an authenticated dev fixture survives swaps
        // between the debug and release-like benchmark APKs. Android CI reads
        // this variant's merged ART profile by path, so a rename must update it.
        create("benchmarkRelease") {
            signingConfig = signingConfigs.getByName("debug")
            buildConfigField("boolean", "ENABLE_PERFORMANCE_TEST_SELECTORS", "true")
        }
        create("nonMinifiedRelease") {
            signingConfig = signingConfigs.getByName("debug")
            buildConfigField("boolean", "ENABLE_PERFORMANCE_TEST_SELECTORS", "true")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        aidl = true
        compose = true
        buildConfig = true
    }
    testOptions {
        // Robolectric-backed screenshot tests render real composables that call
        // stringResource(), so the JVM unit-test classpath must carry the
        // app's merged Android resources.
        unitTests {
            isIncludeAndroidResources = true
        }
    }
    sourceSets {
        getByName("main") {
            @Suppress("DEPRECATION")
            kotlin.srcDir(marmotKitPreparedDir.resolve("kotlin"))
            @Suppress("DEPRECATION")
            jniLibs.srcDir(marmotKitPreparedDir.resolve("jniLibs"))
            jniLibs.srcDir(mediaDecoderPreparedDir.resolve("jniLibs"))
        }
        getByName("test") {
            kotlin.directories.add("src/testSupport/kotlin")
        }
        getByName("androidTest") {
            kotlin.directories.add("src/testSupport/kotlin")
        }
        // The Baseline Profile plugin wires the merged-into-main profile only into
        // shipping release variants, so without this benchmarkRelease carries just
        // the library rules and "BaselineProfile" Macrobenchmarks never measure
        // the app's own profile.
        getByName("benchmarkRelease") {
            baselineProfiles.directories.add("src/main/generated/baselineProfiles")
        }
    }
    packaging {
        jniLibs {
            // Preserve the pinned prebuilt bytes: independent release builds
            // have packaged stripped and unstripped copies of these libraries.
            // Their loadable code is identical, but the ELF metadata differs.
            keepDebugSymbols += setOf("**/libjnidispatch.so", "**/libmarmot_uniffi.so")
            excludes +=
                setOf(
                    "lib/armeabi/libjnidispatch.so",
                    "lib/mips/libjnidispatch.so",
                    "lib/mips64/libjnidispatch.so",
                )
        }
    }
    splits {
        abi {
            // App bundles carry every ABI and let Play generate optimized APKs.
            // Enabling APK splits for the same task produces multiple shrunk
            // resource archives, which AGP cannot package into one AAB.
            isEnable = !productionPlayBundleBuild
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
            isUniversalApk = true
        }
    }
    bundle {
        language {
            // Play installs only the device's system languages from a split
            // bundle, so a locale picked in the app would have no resources.
            enableSplit = false
        }
    }
}

tasks.named("preBuild").configure {
    dependsOn(prepareMarmotKitArtifact, stageMarmotKitApiSignature)
}

// AGP exposes the prepared Kotlin directory to source-aware quality plugins.
// Declare its producer explicitly so a combined lint/build invocation is valid
// under Gradle 9's task dependency checks even though ktlint excludes the files.
tasks.matching { it.name.startsWith("runKtlint") }.configureEach {
    dependsOn(prepareMarmotKitArtifact)
}

abstract class UtcBuildDateValueSource : ValueSource<String, UtcBuildDateValueSource.Params> {
    interface Params : ValueSourceParameters {
        val allowFixtureClockOverride: Property<Boolean>
    }

    override fun obtain(): String {
        val epochSeconds =
            if (parameters.allowFixtureClockOverride.getOrElse(false)) {
                System.getenv("WHITENOISE_TEST_UTC_BUILD_DATE_EPOCH")?.trim()?.toLongOrNull()
            } else {
                null
            }
        return if (epochSeconds != null) {
            Instant
                .ofEpochSecond(epochSeconds)
                .atOffset(ZoneOffset.UTC)
                .toLocalDate()
                .toString()
        } else {
            LocalDate.now(ZoneOffset.UTC).toString()
        }
    }
}

androidComponents {
    beforeVariants(selector().all()) { variantBuilder ->
        val environment =
            variantBuilder.productFlavors
                .firstOrNull { it.first == "environment" }
                ?.second
        val enabled =
            when (environment) {
                "dev" ->
                    variantBuilder.buildType in
                        setOf(
                            "debug",
                            "benchmarkRelease",
                            "nonMinifiedRelease",
                        )
                "preview" ->
                    variantBuilder.buildType == "release" ||
                        ((previewE2eTestBuild || previewProviderMatrixBuild) && variantBuilder.buildType == "debug")
                "production", "staging" -> variantBuilder.buildType == "release"
                else -> true
            }
        variantBuilder.enable =
            enabled &&
            (!productionPlayBundleBuild || environment != "production" || variantBuilder.name == "productionPlayRelease")
        // AGP 9.5 creates Compose Preview tasks for every enabled variant, including
        // benchmark variants whose unit tests the Baseline Profile plugin disables.
        if (variantBuilder.enable) {
            variantBuilder.hostTests.getValue(HostTestBuilder.UNIT_TEST_TYPE).enable = true
        }
    }

    // Embed short commit SHA + build date into every release APK filename so
    // multiple CI builds against master don't produce identically named APKs.
    // Local builds without GITHUB_SHA fall back to "local".
    // Declared via ValueSource so Gradle's configuration cache re-evaluates today's
    // UTC date on every build and invalidates when the UTC day changes.
    // Real builds always use today's UTC date; the deterministic clock override is
    // strictly scoped to the UTC cache fixture task.
    // See issue #992.
    val allowUtcBuildDateFixtureOverride =
        gradle.startParameter.taskNames == listOf(":app:printStagingApkNames")
    val buildDate =
        providers
            .of(UtcBuildDateValueSource::class) {
                parameters.allowFixtureClockOverride.set(allowUtcBuildDateFixtureOverride)
            }.get()

    onVariants(selector().withBuildType("release")) { variant ->
        variant.outputs.forEach { output ->
            val currentName = output.outputFileName.get()
            val stem = currentName.removeSuffix(".apk")
            val suffix = if (currentName.endsWith(".apk")) ".apk" else ""
            output.outputFileName.set("$stem-$buildDate-$buildShortSha$suffix")
        }
    }

    // Emit per-commit revision metadata as a packaged Java resource (loaded by AppRevision.kt)
    // instead of generated Kotlin source so dev CI variants can reuse Kotlin compile, Detekt, and
    // Android Lint build-cache entries across commits (preview and staging still embed the SHA in
    // BuildConfig.VERSION_NAME).
    onVariants { variant ->
        val generateAppRevision =
            tasks.register<GenerateAppRevision>(
                "generate${variant.name.replaceFirstChar(Char::uppercase)}AppRevision",
            ) {
                shortSha.set(buildShortSha)
                fullSha.set(buildFullSha)
                sourcePr.set(if (variant.productFlavors.contains("environment" to "production")) "" else appSourcePr)
            }
        variant.sources.resources?.addGeneratedSourceDirectory(
            generateAppRevision,
            GenerateAppRevision::outputDirectory,
        )
    }

    // Mirror the release-build naming convention onto dev debug APKs during
    // per-PR preview builds so testers can tell PR previews apart on disk in
    // the same way they can tell staging APKs apart.
    if (prNumber != null) {
        onVariants(selector().withBuildType("debug").withFlavor("environment" to "dev")) { variant ->
            variant.outputs.forEach { output ->
                val currentName = output.outputFileName.get()
                val stem = currentName.removeSuffix(".apk")
                val suffix = if (currentName.endsWith(".apk")) ".apk" else ""
                output.outputFileName.set("whitenoise-pr$prNumber-$stem-$buildDate-$buildShortSha$suffix")
            }
        }
    }
}

// Validate resolved tasks, including abbreviations and aggregate entry points,
// before any task runs. Bundle mode must never emit an upload-key-signed APK.
gradle.taskGraph.whenReady {
    val appTasks = allTasks.filter { it.project == project }
    require(
        productionPlayBundleBuild || appTasks.none { it.name == "packageProductionPlayReleaseBundle" },
    ) { "Play AAB builds require -Pwhitenoise.playBundle=true; APK builds must omit it." }
    require(
        !productionPlayBundleBuild ||
            appTasks.none { it.name.startsWith("package") && it.name.endsWith("Release") },
    ) { "Play bundle mode cannot package APKs; run APK tasks separately without -Pwhitenoise.playBundle=true." }
}

// Compose compiler reports are opt-in because they add work and generate a
// large number of files. CI enables the property for an optimized staging
// compilation and publishes both the metrics and stability reports.
val enableComposeCompilerReports =
    providers
        .gradleProperty("whitenoise.enableComposeCompilerReports")
        .map(String::toBooleanStrict)
        .getOrElse(false)

composeCompiler {
    // MarmotKit's UniFFI records are `data class`es with `var` properties, so
    // the compiler infers them Unstable and every Android projection that
    // holds one inherits that. Under strong skipping an unstable parameter is
    // compared by identity, so a value-identical row rebuilt by the next
    // engine update recomposes instead of skipping. The app treats MDK records
    // as immutable values (rebuilt with `copy`, never mutated in place), so
    // declaring them stable restores structural-equality skipping.
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("config/compose-stability.conf"))
    if (enableComposeCompilerReports) {
        metricsDestination = layout.buildDirectory.dir("compose-metrics")
        reportsDestination = layout.buildDirectory.dir("compose-reports")
    }
}

baselineProfile {
    automaticGenerationDuringBuild = false
    dexLayoutOptimization = true
    mergeIntoMain = true
    saveInSrc = true
    warnings {
        // Other environments intentionally expose only their supported release
        // variant; performance tooling is scoped to the safe dev package.
        disabledVariants = false
    }
}

// The producer intentionally has one safe dev/zapstore fixture variant. Point
// every release consumer's profile-only configuration at that artifact without
// adding broad flavor fallbacks to the app's runtime dependency graph.
val baselineProfileEnvironment = objects.named(ProductFlavorAttr::class.java, "dev")
val baselineProfileDistribution = objects.named(ProductFlavorAttr::class.java, "zapstore")
afterEvaluate {
    configurations
        .matching { it.name.endsWith("ReleaseBaselineProfile") }
        .configureEach {
            attributes {
                attribute(ProductFlavorAttr.of("environment"), baselineProfileEnvironment)
                attribute(ProductFlavorAttr.of("distribution"), baselineProfileDistribution)
            }
        }
}

// Task names carry the distribution flavor between the environment and the build
// type (e.g. packageStagingZapstoreRelease…), so match on the environment alone.
// This runs only on release package tasks, so the build type is already implied.
fun releaseSigningConfiguredForPackageTask(taskName: String): Boolean =
    when {
        taskName.contains("Production") -> hasProductionReleaseSigning
        taskName.contains("Staging") -> hasStagingReleaseSigning
        else -> false
    }

fun releaseSigningHintForPackageTask(taskName: String): String =
    when {
        taskName.contains("Production") && productionPlayBundleBuild ->
            "WHITENOISE_PLAY_UPLOAD_KEYSTORE_PATH, WHITENOISE_PLAY_UPLOAD_KEYSTORE_PASSWORD, " +
                "WHITENOISE_PLAY_UPLOAD_KEY_ALIAS, WHITENOISE_PLAY_UPLOAD_KEY_PASSWORD " +
                "(passwords may use the WHITENOISE_PRODUCTION_* or WHITENOISE_* fallback)"

        taskName.contains("Production") ->
            "WHITENOISE_PRODUCTION_KEYSTORE_PATH/PASSWORD/KEY_ALIAS/KEY_PASSWORD " +
                "(or WHITENOISE_KEYSTORE_* fallback)"

        taskName.contains("Staging") ->
            "WHITENOISE_STAGING_KEYSTORE_PATH/PASSWORD/KEY_ALIAS/KEY_PASSWORD"

        else -> "release signing credentials"
    }

val productionApplicationId = "dev.ipf.whitenoise.android"
val mip05PubkeyRegex = Regex("^[0-9a-fA-F]{64}$")
val mip05KemPublicKeyRegex = Regex("^[0-9a-fA-F]{2432}$")

fun isValidProductionPushRelayHint(rawRelayHint: String): Boolean {
    val relayUri = runCatching { URI(rawRelayHint) }.getOrNull() ?: return false
    return relayUri.scheme.equals("wss", ignoreCase = true) &&
        !relayUri.host.isNullOrBlank() &&
        relayUri.userInfo == null &&
        relayUri.fragment == null
}

@DisableCachingByDefault(because = "Validates release Firebase config inputs")
abstract class VerifyProductionFirebaseConfig : DefaultTask() {
    @get:Input
    abstract val mayOmit: Property<Boolean>

    @get:Input
    abstract val expectedApplicationId: Property<String>

    @get:Input
    abstract val configFilePath: Property<String>

    @TaskAction
    fun verify() {
        if (mayOmit.get()) {
            logger.warn("Production Firebase validation skipped for a non-publishable verification build.")
            return
        }
        val configFile = File(configFilePath.get())
        val expectedId = expectedApplicationId.get()
        if (!configFile.isFile) {
            throw GradleException(
                "Production release packaging requires app/google-services.json " +
                    "with an Android client for $expectedId.",
            )
        }
        val root =
            try {
                JsonSlurper().parse(configFile) as? Map<*, *>
            } catch (exception: Exception) {
                throw GradleException(
                    "Unable to parse app/google-services.json for production release packaging.",
                    exception,
                )
            }
        val clients = root?.get("client") as? Iterable<*> ?: emptyList<Any>()
        val packageNames =
            clients
                .mapNotNull { client ->
                    val clientInfo = (client as? Map<*, *>)?.get("client_info") as? Map<*, *>
                    val androidClientInfo = clientInfo?.get("android_client_info") as? Map<*, *>
                    androidClientInfo?.get("package_name") as? String
                }.filter(String::isNotBlank)
                .toSet()
        if (expectedId !in packageNames) {
            throw GradleException(
                "app/google-services.json does not contain an Android client for " +
                    "$expectedId; refusing production release packaging.",
            )
        }
    }
}

@DisableCachingByDefault(because = "Validates release push config inputs")
abstract class VerifyProductionPushConfig : DefaultTask() {
    @get:Input
    abstract val mayOmit: Property<Boolean>

    @get:Input
    abstract val pubkeyValid: Property<Boolean>

    @get:Input
    abstract val kemKeyValid: Property<Boolean>

    @get:Input
    abstract val relayHintValid: Property<Boolean>

    @TaskAction
    fun verify() {
        if (mayOmit.get()) {
            logger.warn("Production push validation skipped for a non-publishable verification build.")
            return
        }
        if (!pubkeyValid.get()) {
            throw GradleException(
                "Production release packaging requires " +
                    "WHITENOISE_PRODUCTION_PUSH_SERVER_PUBKEY_HEX " +
                    "(or WHITENOISE_PUSH_SERVER_PUBKEY_HEX) to be exactly 64 hexadecimal characters.",
            )
        }
        if (!kemKeyValid.get()) {
            throw GradleException(
                "Production release packaging requires " +
                    "WHITENOISE_PRODUCTION_PUSH_SERVER_KEM_PUBLIC_KEY_HEX " +
                    "(or WHITENOISE_PUSH_SERVER_KEM_PUBLIC_KEY_HEX), when set, to be " +
                    "exactly 2432 hexadecimal characters (1216 bytes).",
            )
        }
        if (!relayHintValid.get()) {
            throw GradleException(
                "Production release packaging requires " +
                    "WHITENOISE_PUSH_RELAY_HINT to be a valid wss:// URI.",
            )
        }
    }
}

fun mayOmitProductionReleaseConfig(): Boolean {
    val isUnsignedReproducibleBuild = allowUnsignedRelease && !hasProductionReleaseSigning
    val requestedTasks = gradle.startParameter.taskNames.map { it.substringAfterLast(":") }
    val isDisposableReleaseRuntimeVerifier =
        allowUnconfiguredProductionFirebaseForReleaseRuntimeTest &&
            System.getenv("GITHUB_WORKFLOW") == "Android Release Runtime Verify" &&
            requestedTasks.isNotEmpty() &&
            requestedTasks.all { it == "assembleProductionZapstoreRelease" }

    return isUnsignedReproducibleBuild || isDisposableReleaseRuntimeVerifier
}

val verifyProductionFirebaseConfig =
    tasks.register<VerifyProductionFirebaseConfig>("verifyProductionFirebaseConfig") {
        group = "verification"
        description = "Require Firebase resources for production release packaging"
        mayOmit.set(mayOmitProductionReleaseConfig())
        expectedApplicationId.set(productionApplicationId)
        configFilePath.set(googleServicesConfigFile.absolutePath)
    }

val verifyProductionPushConfig =
    tasks.register<VerifyProductionPushConfig>("verifyProductionPushConfig") {
        group = "verification"
        description = "Require a valid MIP-05 server identity for production release packaging"
        mayOmit.set(mayOmitProductionReleaseConfig())
        pubkeyValid.set(mip05PubkeyRegex.matches(productionPushServerPubkeyHex))
        kemKeyValid.set(
            !(
                productionPushServerKemPublicKeyHex.isNotBlank() &&
                    !mip05KemPublicKeyRegex.matches(productionPushServerKemPublicKeyHex.trim())
            ),
        )
        relayHintValid.set(isValidProductionPushRelayHint(productionPushRelayHint))
    }

// Attach the guard to production packaging entry points and their terminal
// tasks. Manifest/resource inspection stays credential-free, while every
// production APK/AAB graph requires validation. The runtime-verifier exemption
// is restricted to its exact Zapstore assemble task, so it cannot authorize a
// Play publication.
tasks
    .matching {
        (
            it.name.startsWith("assembleProduction") ||
                it.name.startsWith("packageProduction") ||
                it.name.startsWith("bundleProduction")
        ) &&
            (it.name.endsWith("Release") || it.name.endsWith("ReleaseBundle"))
    }.configureEach {
        dependsOn(verifyProductionFirebaseConfig, verifyProductionPushConfig)
    }
tasks
    .matching {
        it.name != "verifyProductionFirebaseConfig" &&
            it.name.contains("Production") &&
            it.name.contains("Release")
    }.configureEach {
        mustRunAfter(verifyProductionFirebaseConfig)
    }

// Fail any release packaging task when signing isn't configured for that
// environment. Checked at execution time so debug builds are never affected; an
// unsigned release APK is uninstallable, so a build that "succeeds" while
// emitting one hides a release-blocking failure. Override with
// WHITENOISE_ALLOW_UNSIGNED_RELEASE=true.
tasks
    .matching {
        it.name.startsWith("package") &&
            (it.name.endsWith("Release") || it.name.endsWith("ReleaseBundle")) &&
            !it.name.contains("BenchmarkRelease") &&
            !it.name.contains("NonMinifiedRelease")
    }.configureEach {
        val packageTaskName = name
        val signingConfigured = releaseSigningConfiguredForPackageTask(packageTaskName)
        val signingHint = releaseSigningHintForPackageTask(packageTaskName)
        val unsignedAllowed = allowUnsignedRelease
        doFirst {
            if (!signingConfigured && !unsignedAllowed) {
                throw GradleException(
                    "Release signing is not configured for $packageTaskName (set $signingHint). " +
                        "Refusing to produce an unsigned release artifact; " +
                        "set WHITENOISE_ALLOW_UNSIGNED_RELEASE=true to override.",
                )
            }
        }
    }

// android-ci shards unit tests across jobs; its coverage job feeds the other shards' binary
// reports into the same verify and report tasks. Unset locally, so nothing changes there.
val koverShardBinaryReports =
    providers.gradleProperty("whitenoise.koverShardReportsDir").map { directory ->
        fileTree(directory) { include("*.ic") }.files
    }

kover {
    currentProject {
        createVariant("statePackageFloor") {
            add("devZapstoreDebug")
        }
    }
    reports {
        filters {
            excludes {
                // Keep coverage focused on app-owned code. These mirror the ktlint
                // exclusions below: prepared MarmotKit sources and Android's
                // generated BuildConfig class.
                classes(
                    "dev.ipf.marmotkit.*",
                    // Exact upstream-generated vector data retains its own provenance.
                    "dev.ipf.whitenoise.android.ui.icons.*",
                    "io.crates.keyring.*",
                    "*.BuildConfig",
                )
            }
        }
        verify {
            // Baseline from origin/master @ ccc33f46169f01ee206d9365c13087cce19a9c8a via
            // `./gradlew :app:koverXmlReportDevZapstoreDebug` (aggregate LINE 68.2958%,
            // BRANCH 53.3771%; state-package LINE 63.3282%). Floors use the measured
            // integer percent with a small safety margin; raise only after a fresh
            // report on the same task.
            rule("aggregate line floor") {
                minBound(68, CoverageUnit.LINE, AggregationType.COVERED_PERCENTAGE)
            }
            rule("aggregate branch floor") {
                bound {
                    minValue = 53
                    coverageUnits = CoverageUnit.BRANCH
                    aggregationForGroup = AggregationType.COVERED_PERCENTAGE
                }
            }
        }
        variant("devZapstoreDebug") {
            additionalBinaryReports.addAll(koverShardBinaryReports)
        }
        variant("statePackageFloor") {
            additionalBinaryReports.addAll(koverShardBinaryReports)
            filters {
                excludes {
                    classes(
                        "dev.ipf.marmotkit.*",
                        "io.crates.keyring.*",
                        "*.BuildConfig",
                    )
                }
                includes {
                    packages("dev.ipf.whitenoise.android.state")
                }
            }
            verify {
                rule("dev.ipf.whitenoise.android.state line floor") {
                    minBound(63, CoverageUnit.LINE, AggregationType.COVERED_PERCENTAGE)
                }
            }
        }
    }
}

detekt {
    // Cover every repository-owned app source set, including future flavors.
    // Prepared MarmotKit sources live outside src/ and are validated as part of
    // their immutable artifact instead.
    source.setFrom(
        fileTree("src") {
            include("**/*.kt")
            exclude("main/generated/material-icons/**")
        },
    )
    // Start from detekt's defaults and keep project-specific changes in one
    // checked-in file. The baseline freezes existing debt; new findings fail.
    buildUponDefaultConfig = true
    config.setFrom(rootProject.file("config/detekt/detekt.yml"))
    baseline = rootProject.file("config/detekt/detekt-baseline.xml")
    parallel = true
}

// Coroutine cancellation and resource rules need type resolution, which plain :app:detekt lacks.
// CI runs this one variant task with only those rules and their own baseline, so the other type-resolved findings
// stay out of scope.
val typeResolvedDetektConfig = rootProject.file("config/detekt/detekt-type-resolved.yml")
// BuildConfig and the translator AIDL interfaces are generated Java that detekt cannot read as source. Compiling
// only those few files against android.jar lets the Kotlin that uses them resolve, without compiling the app.
val typeResolvedDetektGeneratedClasses =
    tasks.register<JavaCompile>("compileDetektGeneratedJavaDevZapstoreDebug") {
        source(tasks.named("generateDevZapstoreDebugBuildConfig"), tasks.named("compileDevZapstoreDebugAidl"))
        include("**/*.java")
        classpath = files(androidComponents.sdkComponents.bootClasspath)
        destinationDirectory.set(layout.buildDirectory.dir("intermediates/detekt_generated_classes/devZapstoreDebug"))
        sourceCompatibility = JavaVersion.VERSION_17.toString()
        targetCompatibility = JavaVersion.VERSION_17.toString()
    }
val typeResolvedDetektBaseline = rootProject.file("config/detekt/detekt-type-resolved-baseline.xml")
// scripts/check_type_resolved_detekt_probes.py adds one known violation per rule to prove the task still fails on them.
val typeResolvedDetektProbes = providers.gradleProperty("typeResolvedDetektProbes").isPresent
tasks.withType<Detekt>().matching { it.name == "detektDevZapstoreDebug" }.configureEach {
    buildUponDefaultConfig.set(false)
    config.setFrom(typeResolvedDetektConfig)
    baseline.set(typeResolvedDetektBaseline)
    if (typeResolvedDetektProbes) source(rootProject.file("config/detekt/type-resolved-probes"))
}
tasks.withType<DetektCreateBaselineTask>().matching { it.name == "detektBaselineDevZapstoreDebug" }.configureEach {
    buildUponDefaultConfig.set(false)
    config.setFrom(typeResolvedDetektConfig)
    baseline.set(typeResolvedDetektBaseline)
}
// The plugin sets each variant task's compile classpath when it links the task, so the generated classes come after.
afterEvaluate {
    tasks.named<Detekt>("detektDevZapstoreDebug") { libraries.from(typeResolvedDetektGeneratedClasses) }
    tasks.named<DetektCreateBaselineTask>("detektBaselineDevZapstoreDebug") {
        classpath.from(typeResolvedDetektGeneratedClasses)
    }
}

// ktlint snapshots Android source directories when applied. Register it after
// the Android DSL adds the shared test fixtures so they stay in its lint inputs.
apply(
    plugin =
        libs.plugins.ktlint
            .get()
            .pluginId,
)

configure<KtlintExtension> {
    // Pin the ktlint engine from the version catalog so rule behavior is
    // stable across plugin upgrades.
    version.set(libs.versions.ktlint.get())
    // Enable ktlint's Android rule set (this is an AGP application module).
    android.set(true)
    ignoreFailures.set(false)
    val changedFilesFilter: Set<String>? =
        providers
            .gradleProperty("whitenoise.ktlintChangedFilesFile")
            .orNull
            ?.takeIf { it.isNotBlank() }
            ?.let { path ->
                val listFile = file(path)
                require(listFile.isFile) { "ktlint changed-files list not found: $path" }
                listFile
                    .readBytes()
                    .toString(Charsets.UTF_8)
                    .split('\u0000')
                    .filter(String::isNotEmpty)
                    .map { rootProject.file(it).canonicalPath.replace('\\', '/') }
                    .toSet()
            }
    filter {
        // Never lint/format prepared MarmotKit sources. They are verified as
        // immutable artifact bytes with their matching native libraries.
        // Normalize separators so the matches also hold on Windows paths.
        fun normalized(path: String) = path.replace('\\', '/')
        // Pinned upstream vector data retains exact geometry and original source formatting.
        exclude { normalized(it.file.path).contains("/generated/material-icons/") }
        exclude { normalized(it.file.path).contains("/marmotkit/") }
        exclude { normalized(it.file.path).contains("marmot_uniffi.kt") }
        exclude { normalized(it.file.path).contains("/io/crates/") }
        exclude { normalized(it.file.path).contains("Keyring.kt") }
        // Generated outputs (BuildConfig, etc.).
        exclude { normalized(it.file.path).contains("/build/") }
        if (changedFilesFilter != null) {
            exclude { element ->
                !element.isDirectory && normalized(element.file.canonicalPath) !in changedFilesFilter
            }
        }
    }
}

dependencies {
    val bouncyCastleVersion = providers.gradleProperty("bouncycastle.version").get()

    constraints {
        // Each test configuration imports the BOM independently; declare the same strict
        // Material3 pin at every root so test dependencies cannot conflict with the app.
        listOf("implementation", "testImplementation", "androidTestImplementation").forEach { configuration ->
            listOf("material3", "material3-android", "material3-ripple", "material3-ripple-android").forEach { module ->
                add(configuration, "androidx.compose.material3:$module") {
                    version { strictly(libs.versions.material3.get()) }
                    because("preserve the accepted Material3 component and screenshot baseline pin")
                }
            }
        }
        testImplementation("org.bouncycastle:bcprov-jdk18on:$bouncyCastleVersion") {
            because("Bouncy Castle 1.86 includes the 1.85 and 1.86 security fixes")
        }
        testImplementation("org.bouncycastle:bcpkix-jdk18on:$bouncyCastleVersion") {
            because("keep Bouncy Castle test modules on one security-fixed release")
        }
        testImplementation("org.bouncycastle:bcutil-jdk18on:$bouncyCastleVersion") {
            because("keep Bouncy Castle test modules on one security-fixed release")
        }
    }

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.fragment)
    implementation(libs.maplibre.android)
    implementation(libs.androidsvg)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.emoji2.emojipicker)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.window)
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    implementation(libs.zxing.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.media3.common)
    implementation(libs.androidx.media3.ui)
    implementation(libs.kotlinx.coroutines.android)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
    implementation(libs.play.services.base)
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.tracing)
    implementation(libs.okhttp)
    implementation(libs.jsoup)
    // One profile is generated from the authenticated dev/zapstore fixture and
    // merged into main for every release consumer. Select that producer
    // configuration explicitly so staging/play/production consumers do not
    // demand unsafe benchmark variants with their own package identities.
    baselineProfile(
        project(
            path = ":benchmark",
            configuration = "devZapstoreReleaseBaselineProfile",
        ),
    )
    // EXIF privacy fixtures retain this test-only dependency after ML Kit runtime removal.
    testImplementation("androidx.exifinterface:exifinterface:1.4.2")
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp)
    testImplementation(libs.okhttp.mockwebserver)
    // Real org.json for JVM unit tests — the android.jar stubs throw on use.
    testImplementation(libs.org.json)
    // Roborazzi Compose screenshot tests run on the JVM via Robolectric, so the
    // Compose tooling + Roborazzi artifacts live on the unit-test classpath.
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.test.uiautomator)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

android.sourceSets.named("test") {
    resources.directories.add(rootProject.file("fuzz/build/app-fuzz-synthetic-corpus/fuzz-synthetic-corpus").path)
}

tasks.withType<Test>().configureEach {
    // Robolectric 4.17 requires these module openings on JDK 17+ (including CI).
    // Apply them to the test JVMs, not the Gradle daemon or the shipped app.
    // https://robolectric.org/getting-started/#running-with-java-17-and-higher
    jvmArgs(
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.util=ALL-UNNAMED",
        "--add-opens=java.base/java.io=ALL-UNNAMED",
        "--add-opens=java.base/java.net=ALL-UNNAMED",
        "--add-opens=java.base/java.security=ALL-UNNAMED",
        "--add-opens=java.base/java.text=ALL-UNNAMED",
        "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
        "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
    )
    // Resource-backed Robolectric tests retain Android SDK sandboxes across the large unit suite, and
    // a 1 GiB G1 heap spent much of the run collecting. Full Zapstore suite, six forks, wn-build-server:
    //   1 GiB G1:                          6m33s, 52.7 CPU-minutes
    //   2 GiB ParallelGC, two GC threads:   5m12s, 31.2 CPU-minutes (27 GB peak for all forks)
    // Two GC threads per fork keep collector bursts within the CI CPU budget.
    maxHeapSize = "2g"
    jvmArgs("-XX:+UseParallelGC", "-XX:ParallelGCThreads=2")
    // InvariantGateRegistryTest reads the registry from disk, so a registry-only edit must invalidate local
    // incremental/cached unit-test results instead of leaving every unit-test variant UP-TO-DATE.
    inputs
        .files(
            rootProject.file("docs/invariant-gates.md"),
            rootProject.fileTree("docs/invariant-gates"),
        ).withPropertyName("invariantGateRegistry")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // DependencySecurityPolicyCoverageTest reads the policy and both enforcers from disk for the same reason.
    inputs
        .files(
            rootProject.file("gradle/dependency-security.json"),
            rootProject.file("gradle/dependency-security.settings.gradle"),
            rootProject.file("scripts/verify_dependency_security.py"),
        ).withPropertyName("dependencySecurityPolicy")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // AndroidPrPreviewWorkflowCoverageTest scans every workflow file under .github/workflows, and
    // AndroidReleaseRuntimeWorkflowCoverageTest reads the release-runtime workflow and shell verifier from disk.
    inputs
        .files(
            rootProject.fileTree(".github/workflows") { include("*.yml", "*.yaml") },
            rootProject.file("scripts/verify-release-runtime.sh"),
        ).withPropertyName("releaseRuntimeWorkflowGates")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // Any instrumented Kotlin test can be registered, even without the CoverageTest suffix. Unit-test tasks do
    // not compile these sources, so their additions, deletions and renames must invalidate cached validation.
    inputs
        .files(rootProject.fileTree("app/src/androidTest") { include("**/*.kt") })
        .withPropertyName("instrumentedInvariantGates")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // AndroidManifestShareTargetTest and VideoMetadataScrubberFixtureTest read non-Kotlin androidTest files.
    inputs
        .files(
            rootProject.file("app/src/androidTest/AndroidManifest.xml"),
            rootProject.fileTree("app/src/androidTest/assets/video-metadata"),
        ).withPropertyName("androidTestFixtureFiles")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // CI verifies goldens in the complete variant test suites; these inputs also
    // keep focused local verifyRoborazzi tasks correct.
    // Include the custom baseline directory in Gradle's input fingerprint so a
    // baseline-only change cannot reuse stale verification outputs. This also
    // intentionally invalidates full-suite outputs on baseline-only commits.
    if (name in setOf("testDevZapstoreDebugUnitTest", "testDevPlayDebugUnitTest")) {
        inputs
            .files(layout.projectDirectory.dir("src/test/snapshots").asFileTree)
            .withPropertyName("roborazziSnapshots")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
    // A failed assertion's message (expected vs actual) must reach the CI log: the reports are not uploaded,
    // so the default short format left only "AssertionError at File.kt:162" to diagnose from.
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    // A worker killed by the CI timeout never uploads reports. Keep its last entered test visible in the CI log.
    if (providers.environmentVariable("CI").orNull == "true") {
        testLogging.events = testLogging.events + org.gradle.api.tasks.testing.logging.TestLogEvent.STARTED
    }
}

tasks.register<Test>("replayAppFuzzSyntheticCorpus") {
    group = "verification"
    description = "Replay checked-in synthetic fuzz corpora through named app unit suites"
    dependsOn(":fuzz:syncAppFuzzSyntheticCorpus")
}

// AGP 9.5 compresses unit-test resources directly; older AGP versions process them first.
// Both consumers must wait for the generated corpus before reading its source directory.
tasks
    .matching {
        (it.name.startsWith("process") || it.name.startsWith("compress")) && it.name.endsWith("UnitTestJavaRes")
    }.configureEach {
        dependsOn(":fuzz:syncAppFuzzSyntheticCorpus")
    }

tasks.named<Test>("replayAppFuzzSyntheticCorpus").configure {
    val reference = tasks.named<Test>("testDevZapstoreDebugUnitTest").get()
    testClassesDirs = reference.testClassesDirs
    classpath = reference.classpath
    reference.taskDependencies.getDependencies(reference).forEach { dependency ->
        dependsOn(dependency)
    }
    filter {
        includeTestsMatching("dev.ipf.whitenoise.android.updates.NostrEventVerifierTest")
        includeTestsMatching("dev.ipf.whitenoise.android.updates.ZapstoreEventsTest")
        includeTestsMatching("dev.ipf.whitenoise.android.updates.ZapstoreReleaseClientTest")
        includeTestsMatching("dev.ipf.whitenoise.android.core.ProfileLinkTest")
        includeTestsMatching("dev.ipf.whitenoise.android.core.RecipientReferenceTest")
        includeTestsMatching("dev.ipf.whitenoise.android.core.GroupSystemEventsTest")
        includeTestsMatching("dev.ipf.whitenoise.android.media.MediaReferenceSupportTest")
        includeTestsMatching("dev.ipf.whitenoise.android.amber.Nip55SignerParsingTest")
    }
}

tasks.configureEach {
    if (name == "koverVerifyDevZapstoreDebug") {
        dependsOn("koverVerifyStatePackageFloor")
    }
    // Android's aidl tool embeds its full command line (including a random -d/tmp/aidl<id>.d
    // depfile path and runner/transform paths) in a ` * Using: ...` header comment inside every
    // generated Java file. Two jobs that restore different cached AidlCompile entries then
    // fingerprint different javaSources and miss compile*Kotlin / compile*JavaWithJavac.
    // Normalize that volatile comment before Gradle packs AidlCompile outputs into the cache.
    if (name.startsWith("compile") && name.endsWith("Aidl")) {
        // Explicit cache-key input invalidates pre-fix AidlCompile cache entries once.
        inputs.property("aidlHeaderNormalized", "v1")
        doLast {
            val usingHeader = Regex("(?m)^ \\* Using: .*$")
            outputs.files.files.forEach { root ->
                if (!root.exists()) return@forEach
                root.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { javaFile ->
                    val original = javaFile.readText()
                    val normalized = original.replace(usingHeader, " * Using: aidl")
                    if (normalized != original) {
                        javaFile.writeText(normalized)
                    }
                }
            }
        }
    }
}

// Optional operator checks read generated values, including local.properties precedence.
listOf("staging", "production").forEach { environment ->
    val title = environment.replaceFirstChar(Char::uppercaseChar)
    tasks.register<Exec>("verify${title}ProductAnalyticsConfig") {
        group = "verification"
        description = "Validate resolved $environment Aptabase configuration without printing values"
        dependsOn("generate${title}ZapstoreReleaseBuildConfig")
        commandLine(
            "python3",
            rootProject.file("scripts/check_product_analytics_config.py").absolutePath,
            layout.buildDirectory
                .file(
                    "generated/source/buildConfig/${environment}Zapstore/release/dev/ipf/whitenoise/android/BuildConfig.java",
                ).get()
                .asFile.absolutePath,
        )
    }
}

// Audited upstream vector data for the exact used icon set; no extended icon runtime.
android.sourceSets.named("main") {
    kotlin.srcDir("src/main/generated/material-icons")
}

/** Writes deterministic `META-INF/whitenoise-app-revision.properties` for [AppRevision]. */
abstract class GenerateAppRevision : DefaultTask() {
    @get:Input
    abstract val shortSha: Property<String>

    @get:Input
    abstract val fullSha: Property<String>

    @get:Input
    abstract val sourcePr: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        val file = outputDirectory.file("META-INF/whitenoise-app-revision.properties").get().asFile
        file.parentFile.mkdirs()
        file.writeText(
            """
            |short_sha=${shortSha.get()}
            |full_sha=${fullSha.get()}
            |source_pr=${sourcePr.get()}
            |
            """.trimMargin(),
        )
    }
}
