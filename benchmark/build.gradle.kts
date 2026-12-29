plugins {
    alias(libs.plugins.android.test)
    alias(libs.plugins.androidx.baselineprofile)
    alias(libs.plugins.ktlint)
}

android {
    namespace = "dev.ipf.whitenoise.android.benchmark"
    compileSdk {
        version =
            release(37) {
                minorApiLevel = 1
            }
    }

    defaultConfig {
        minSdk = 34
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        testInstrumentationRunnerArguments["androidx.benchmark.output.enable"] = "true"
    }

    flavorDimensions += "environment"
    flavorDimensions += "distribution"
    productFlavors {
        create("dev") {
            dimension = "environment"
        }
        create("zapstore") {
            dimension = "distribution"
        }
    }

    targetProjectPath = ":app"
    experimentalProperties["android.experimental.self-instrumenting"] = true

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

baselineProfile {
    // Profile generation uses the authenticated physical-device fixture. An
    // ephemeral AOSP managed device cannot exercise MDK's real group journeys.
    useConnectedDevices = true
}

ktlint {
    version.set(libs.versions.ktlint.get())
    android.set(true)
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
        if (changedFilesFilter != null) {
            exclude { element ->
                !element.isDirectory && element.file.canonicalPath.replace('\\', '/') !in changedFilesFilter
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.benchmark.macro.junit4)
    implementation(libs.androidx.junit)
    implementation(libs.androidx.test.uiautomator)
}
