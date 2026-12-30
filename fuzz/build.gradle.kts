import java.time.Duration

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.ktlint)
}

kotlin {
    jvmToolchain(17)
}

ktlint {
    version.set(libs.versions.ktlint.get())
    filter {
        exclude("**/fuzz-production-sources/**")
        exclude("**/build/generated/**")
    }
}

// Synced app parser copies are linted in :app; only fuzz-owned main sources matter here.
tasks.named("ktlintMainSourceSetCheck").configure {
    enabled = false
}

val appProductionRoot = rootProject.file("app/src/main/java")

val fuzzProductionIncludes =
    listOf(
        "dev/ipf/whitenoise/android/core/nostr/NostrEvent.kt",
        "dev/ipf/whitenoise/android/core/nostr/NostrRelayFrames.kt",
        "dev/ipf/whitenoise/android/core/CanonicalNpub.kt",
        "dev/ipf/whitenoise/android/core/ProfileLink.kt",
        "dev/ipf/whitenoise/android/core/SensitiveQrUriGuard.kt",
        "dev/ipf/whitenoise/android/core/RecipientReference.kt",
        "dev/ipf/whitenoise/android/core/GroupSystemEventJson.kt",
        "dev/ipf/whitenoise/android/amber/Nip55SignerPure.kt",
        "dev/ipf/whitenoise/android/media/ImageContainerBytes.kt",
        "dev/ipf/whitenoise/android/media/JpegIccProfileValidator.kt",
        "dev/ipf/whitenoise/android/media/AnimationSourceAdmission.kt",
        "dev/ipf/whitenoise/android/media/AnimationSourceGif.kt",
        "dev/ipf/whitenoise/android/media/AnimationSourceWebp.kt",
    )

val syncFuzzProductionSources =
    tasks.register<Sync>("syncFuzzProductionSources") {
        from(appProductionRoot) {
            include(fuzzProductionIncludes)
        }
        into(layout.buildDirectory.dir("generated/fuzz-production-sources"))
    }

sourceSets {
    main {
        kotlin {
            srcDir("src/main/kotlin")
            srcDir(syncFuzzProductionSources.map { it.destinationDir })
        }
    }
}

dependencies {
    implementation(libs.org.json)
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.jazzer.junit)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    dependsOn(syncFuzzProductionSources)
}

tasks.test {
    useJUnitPlatform {
        excludeTags("fuzz-triage-selfcheck")
    }
    testLogging {
        events("passed", "skipped", "failed")
    }
}

data class FuzzCampaignTarget(
    val taskName: String,
    val testClass: String,
    val methodName: String,
    val seedCorpusPath: String,
)

val fuzzCampaignTargets =
    listOf(
        FuzzCampaignTarget(
            taskName = "fuzzZapstoreProtocol",
            testClass = "dev.ipf.whitenoise.android.fuzz.ZapstoreProtocolFuzzTest",
            methodName = "fuzzZapstoreProtocol",
            seedCorpusPath =
                "src/test/resources/dev/ipf/whitenoise/android/fuzz/" +
                    "ZapstoreProtocolFuzzTestInputs/fuzzZapstoreProtocol",
        ),
        FuzzCampaignTarget(
            taskName = "fuzzIdentityReference",
            testClass = "dev.ipf.whitenoise.android.fuzz.IdentityReferenceFuzzTest",
            methodName = "fuzzIdentityReference",
            seedCorpusPath =
                "src/test/resources/dev/ipf/whitenoise/android/fuzz/" +
                    "IdentityReferenceFuzzTestInputs/fuzzIdentityReference",
        ),
        FuzzCampaignTarget(
            taskName = "fuzzGroupSystemEvent",
            testClass = "dev.ipf.whitenoise.android.fuzz.GroupSystemEventFuzzTest",
            methodName = "fuzzGroupSystemEvent",
            seedCorpusPath =
                "src/test/resources/dev/ipf/whitenoise/android/fuzz/" +
                    "GroupSystemEventFuzzTestInputs/fuzzGroupSystemEvent",
        ),
        FuzzCampaignTarget(
            taskName = "fuzzNip55SignerProtocol",
            testClass = "dev.ipf.whitenoise.android.fuzz.Nip55SignerProtocolFuzzTest",
            methodName = "fuzzNip55SignerProtocol",
            seedCorpusPath =
                "src/test/resources/dev/ipf/whitenoise/android/fuzz/" +
                    "Nip55SignerProtocolFuzzTestInputs/fuzzNip55SignerProtocol",
        ),
        FuzzCampaignTarget(
            taskName = "fuzzImageContainerBytes",
            testClass = "dev.ipf.whitenoise.android.fuzz.ImageContainerBytesFuzzTest",
            methodName = "fuzzImageContainerBytes",
            seedCorpusPath =
                "src/test/resources/dev/ipf/whitenoise/android/fuzz/" +
                    "ImageContainerBytesFuzzTestInputs/fuzzImageContainerBytes",
        ),
    )

val fuzzReplayCorpusDir = layout.buildDirectory.dir("fuzz-replay-corpus")
val targetedReplaySelfCheckDir = layout.buildDirectory.dir("targeted-replay-self-check")
val appFuzzSyntheticCorpusDir = layout.buildDirectory.dir("app-fuzz-synthetic-corpus")
val appFuzzSyntheticCorpusRoot = appFuzzSyntheticCorpusDir.map { it.dir("fuzz-synthetic-corpus") }
val fuzzReplayOverlayProbe =
    "dev/ipf/whitenoise/android/fuzz/ZapstoreProtocolFuzzTestInputs/" +
        "fuzzZapstoreProtocol/overlay_replay_probe.input"

val syncFuzzReplayCorpus =
    tasks.register<Sync>("syncFuzzReplayCorpus") {
        from(layout.projectDirectory.dir("src/test/resources")) {
            exclude("dev/ipf/whitenoise/android/fuzz/*FuzzTestInputs/**")
        }
        fuzzCampaignTargets.forEach { target ->
            val classSimpleName = target.testClass.substringAfterLast('.')
            val destination =
                "dev/ipf/whitenoise/android/fuzz/" +
                    "${classSimpleName}Inputs/${target.methodName}"
            from(layout.projectDirectory.dir(target.seedCorpusPath)) {
                into(destination)
            }
            from(layout.projectDirectory.dir("regression-corpus/${target.taskName}")) {
                into(destination)
            }
        }
        val replayInputsDir = project.findProperty("fuzzReplayInputsDir")?.toString()
        if (replayInputsDir != null) {
            from(rootProject.file(replayInputsDir))
        }
        into(fuzzReplayCorpusDir)
    }

val targetedReplaySelfCheckTargets =
    fuzzCampaignTargets.filter { target ->
        target.taskName == "fuzzIdentityReference" ||
            target.taskName == "fuzzNip55SignerProtocol"
    }

val syncTargetedReplaySelfCheck =
    tasks.register<Sync>("syncTargetedReplaySelfCheck") {
        from(layout.projectDirectory.dir("src/test/resources")) {
            exclude("dev/ipf/whitenoise/android/fuzz/*FuzzTestInputs/**")
        }
        targetedReplaySelfCheckTargets.forEach { target ->
            val classSimpleName = target.testClass.substringAfterLast('.')
            val destination =
                "dev/ipf/whitenoise/android/fuzz/" +
                    "${classSimpleName}Inputs/${target.methodName}"
            from(layout.projectDirectory.dir(target.seedCorpusPath)) {
                into(destination)
            }
        }
        into(targetedReplaySelfCheckDir)
    }

val syncAppFuzzSyntheticCorpus =
    tasks.register<Sync>("syncAppFuzzSyntheticCorpus") {
        fuzzCampaignTargets.forEach { target ->
            from(layout.projectDirectory.dir(target.seedCorpusPath)) {
                into(target.taskName)
            }
            from(layout.projectDirectory.dir("regression-corpus/${target.taskName}")) {
                into(target.taskName)
            }
        }
        into(appFuzzSyntheticCorpusRoot)
    }

tasks.named<Test>("test") {
    dependsOn(syncFuzzReplayCorpus)
}

fun Test.configureFuzzReplay(
    replayCorpusOutput: File,
    targetedReplay: Boolean,
) {
    val testResourcesOutput =
        sourceSets.test
            .get()
            .output.resourcesDir
    testClassesDirs =
        sourceSets.test
            .get()
            .output.classesDirs
    classpath =
        sourceSets.test
            .get()
            .runtimeClasspath
            .filter { file -> file != testResourcesOutput }
            .plus(files(replayCorpusOutput))
    useJUnitPlatform {
        includeTags("jazzer")
        if (!targetedReplay) {
            excludeTags("fuzz-triage-selfcheck")
        }
    }
    timeout.set(Duration.ofMinutes(5))
    if (!targetedReplay) {
        val junitXmlOutput = reports.junitXml.outputLocation
        val overlayProbe = fuzzReplayOverlayProbe
        doLast {
            val xmlDir = junitXmlOutput.get().asFile
            val zapstoreReports =
                xmlDir
                    .walkTopDown()
                    .filter { file ->
                        file.isFile &&
                            file.name == "TEST-dev.ipf.whitenoise.android.fuzz.ZapstoreProtocolFuzzTest.xml"
                    }.toList()
            if (zapstoreReports.isEmpty()) {
                error(
                    "replayFuzzRegression did not produce " +
                        "TEST-dev.ipf.whitenoise.android.fuzz.ZapstoreProtocolFuzzTest.xml",
                )
            }
            val overlayProbeListed =
                zapstoreReports.any { xml ->
                    xml.readText().contains("overlay_replay_probe.input")
                }
            if (!overlayProbeListed) {
                error(
                    "replayFuzzRegression did not execute regression overlay probe " +
                        overlayProbe,
                )
            }
        }
    }
}

tasks.register<Test>("replayFuzzRegression") {
    group = "verification"
    description = "Replay checked-in fuzz regression corpora without unbounded fuzzing"
    dependsOn(tasks.testClasses, syncFuzzReplayCorpus)
    configureFuzzReplay(
        replayCorpusOutput = syncFuzzReplayCorpus.get().destinationDir,
        targetedReplay = project.findProperty("fuzzReplayInputsDir") != null,
    )
}

val replayTargetedFuzzRegressionSelfCheck =
    tasks.register<Test>("replayTargetedFuzzRegressionSelfCheck") {
        group = "verification"
        description = "Replay passing Identity and NIP-55 corpora through the targeted path"
        dependsOn(tasks.testClasses, syncTargetedReplaySelfCheck)
        configureFuzzReplay(
            replayCorpusOutput = syncTargetedReplaySelfCheck.get().destinationDir,
            targetedReplay = true,
        )
        filter {
            targetedReplaySelfCheckTargets.forEach { target ->
                includeTestsMatching(target.testClass)
            }
        }
    }

tasks.register("replayAllFuzzRegression") {
    group = "verification"
    description = "Replay :fuzz Jazzer corpora and app-side synthetic corpus suites"
    dependsOn(
        tasks.named("replayFuzzRegression"),
        replayTargetedFuzzRegressionSelfCheck,
        ":app:replayAppFuzzSyntheticCorpus",
    )
}

val fuzzJobsApplied = "-jobs=2"
val fuzzWorkersApplied = "-workers=2"
val fuzzMaxLen = "65536"

fun durationToSeconds(duration: String): Int {
    val match =
        Regex("""(?i)^(\d+)([smh])$""").matchEntire(duration.trim())
            ?: error("Unsupported fuzz duration: $duration")
    val value = match.groupValues[1].toLong()
    return when (match.groupValues[2].lowercase()) {
        "s" -> value.toInt()
        "m" -> (value * 60).toInt()
        "h" -> (value * 3600).toInt()
        else -> error("Unsupported fuzz duration unit: $duration")
    }.coerceAtLeast(1)
}

fun org.gradle.api.tasks.JavaExec.configureFuzzCampaign(target: FuzzCampaignTarget) {
    group = "fuzzing"
    description = "Bounded standalone Jazzer campaign for ${target.taskName}"
    dependsOn(tasks.testClasses)
    mainClass.set("com.code_intelligence.jazzer.Jazzer")
    classpath = sourceSets.test.get().runtimeClasspath
    val corpusDir =
        layout.buildDirectory
            .dir("cifuzz-corpus/${target.taskName}")
    val seedCorpusDir = layout.projectDirectory.dir(target.seedCorpusPath).asFile
    workingDir = corpusDir.get().asFile
    val maxHeap = providers.gradleProperty("fuzzMaxHeap").orNull ?: "2g"
    jvmArgs = listOf("-Xmx$maxHeap")
    val targetClass = target.testClass
    val targetMethod = target.methodName
    val maxLen = fuzzMaxLen
    val jobsArg = fuzzJobsApplied
    val workersArg = fuzzWorkersApplied
    val totalRuns = providers.gradleProperty("fuzzRuns").orNull?.takeIf { it.isNotBlank() }
    val maxDurationSeconds =
        if (totalRuns == null) {
            durationToSeconds(providers.gradleProperty("fuzzMaxDuration").orNull ?: "3m")
        } else {
            0
        }
    doFirst {
        val corpusRoot = corpusDir.get().asFile
        corpusRoot.mkdirs()
        val evolvingCorpusDir = corpusRoot.resolve("generated").apply { mkdirs() }
        val jazzerArgs =
            mutableListOf(
                "--target_class=$targetClass",
                "--target_method=$targetMethod",
                "-max_len=$maxLen",
                jobsArg,
                workersArg,
                evolvingCorpusDir.absolutePath,
                seedCorpusDir.absolutePath,
            )
        if (totalRuns != null) {
            jazzerArgs += "-runs=$totalRuns"
        } else {
            jazzerArgs += "-max_total_time=$maxDurationSeconds"
        }
        args = jazzerArgs
    }
}

val fuzzTriageSelfCheckTarget =
    FuzzCampaignTarget(
        taskName = "fuzzTriageSelfCheck",
        testClass = "dev.ipf.whitenoise.android.fuzz.FuzzTriageSelfCheck",
        methodName = "fuzzTriageSelfCheck",
        seedCorpusPath =
            "src/test/resources/dev/ipf/whitenoise/android/fuzz/" +
                "FuzzTriageSelfCheckInputs/fuzzTriageSelfCheck",
    )

(listOf(fuzzTriageSelfCheckTarget) + fuzzCampaignTargets).forEach { target ->
    tasks.register<JavaExec>(target.taskName) {
        configureFuzzCampaign(target)
    }
}

tasks.register<JavaExec>("fuzzMinimizeCrash") {
    group = "fuzzing"
    description = "Minimize a standalone Jazzer crash artifact for triage"
    dependsOn(tasks.testClasses)
    mainClass.set("com.code_intelligence.jazzer.Jazzer")
    classpath = sourceSets.test.get().runtimeClasspath
    val maxHeap = providers.gradleProperty("fuzzMaxHeap").orNull ?: "2g"
    jvmArgs = listOf("-Xmx$maxHeap")
    val minimizeTask = providers.gradleProperty("fuzzMinimizeTask").orNull
    val minimizeInput = providers.gradleProperty("fuzzMinimizeInput").orNull
    val minimizeOutputDir = providers.gradleProperty("fuzzMinimizeOutputDir").orNull
    val rootDirFile = rootProject.layout.projectDirectory.asFile
    val targetsByName =
        (listOf(fuzzTriageSelfCheckTarget) + fuzzCampaignTargets)
            .associate { it.taskName to (it.testClass to it.methodName) }
    val maxLen = fuzzMaxLen
    doFirst {
        val requestedTask =
            minimizeTask
                ?: error("Set -PfuzzMinimizeTask to a :fuzz JavaExec task name (for example fuzzIdentityReference)")
        val requestedInput =
            minimizeInput
                ?: error("Set -PfuzzMinimizeInput to the crash artifact path")
        val requestedOutputDir =
            minimizeOutputDir
                ?: error("Set -PfuzzMinimizeOutputDir to the minimization output directory")
        val (targetClass, targetMethod) =
            targetsByName[requestedTask]
                ?: error("Unknown fuzz minimize task: $requestedTask")
        val minimizeInputFile = rootDirFile.resolve(requestedInput).absoluteFile
        val outputDir = rootDirFile.resolve(requestedOutputDir).absoluteFile.apply { mkdirs() }
        workingDir = outputDir
        args =
            listOf(
                "--target_class=$targetClass",
                "--target_method=$targetMethod",
                "-max_len=$maxLen",
                "-max_total_time=30",
                "-minimize_crash=1",
                "-exact_artifact_path=${outputDir.resolve("minimized-crash")}",
                minimizeInputFile.absolutePath,
            )
    }
}

tasks.register<Exec>("fuzzScheduledDryRun") {
    group = "fuzzing"
    description = "Sequential bounded fuzz campaigns for all phase-1 targets (scheduled CI style)"
    val script = rootProject.file("scripts/fuzz-run-campaign.sh")
    commandLine(script)
    environment(
        mapOf(
            "FUZZ_MAX_DURATION" to (project.findProperty("fuzzMaxDuration")?.toString() ?: "3m"),
            "FUZZ_MAX_HEAP" to (project.findProperty("fuzzMaxHeap")?.toString() ?: "2g"),
            "FUZZ_JOBS_APPLIED" to fuzzJobsApplied,
            "FUZZ_WORKERS_APPLIED" to fuzzWorkersApplied,
        ),
    )
    project.findProperty("fuzzRuns")?.toString()?.takeIf { it.isNotBlank() }?.let { runs ->
        environment("FUZZ_RUNS", runs)
    }
}
