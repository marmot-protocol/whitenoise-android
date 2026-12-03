package dev.ipf.whitenoise.android.diagnostics

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Release R8 strips only `Log.v` and `Log.d`; the named diagnostic and audio loggers write to release Logcat only
 * behind their exact gates and never hand it a caught Throwable outside a debug guard (#4621).
 */
class ReleaseLogHygieneCoverageTest {
    @Test
    fun releaseR8StripsExactlyVerboseAndDebugLogCalls() {
        val rules = appModuleSource("proguard-rules.pro")
        assertEquals(setOf("public static int v(...);", "public static int d(...);"), logStripMembers(rules))
        assertFalse("-dontoptimize would keep stripped Log calls", disablesOptimization(rules))
    }

    @Test
    fun releaseTelemetryThatMustSurviveR8LogsAtInfoOrAbove() {
        assertFalse(STRIPPED_LOG_CALL.containsMatchIn(appModuleSource("$SOURCE/diagnostics/PerformanceDiagnostics.kt")))
        val thumbnails =
            appModuleSource("$SOURCE/state/DisplayThumbnailRequest.kt").functionBody("recordDisplayThumbnailEvent")
        assertGuardedOnlyCall(
            thumbnails,
            "Log.i(DISPLAY_THUMBNAIL_STATS_TAG",
            "Log.isLoggable(DISPLAY_THUMBNAIL_STATS_TAG, Log.DEBUG)",
        )
    }

    /** A release build reads `BuildConfig.DEBUG` directly; the only seam narrows a debug test build to release. */
    @Test
    fun diagnosticLogcatGateReadsTheBuildTypeDirectly() {
        val dictation = appModuleSource("$SOURCE/audio/DictationDiagnostics.kt")
        val normalized = dictation.replace(Regex("""\s+"""), " ")
        assertTrue(
            normalized.contains(
                "internal fun diagnosticLogcatAllowed(recording: Boolean): Boolean { " +
                    "val debugBuild = BuildConfig.DEBUG && !simulatedReleaseBuild return recording || debugBuild }",
            ),
        )
        assertTrue(normalized.contains("import dev.ipf.whitenoise.android.BuildConfig "))
        assertTrue(normalized.contains("@Volatile private var simulatedReleaseBuild = false"))
        val writes = Regex("""\bsimulatedReleaseBuild\s*=\s*(\w+)""").findAll(dictation).map { it.groupValues[1] }
        assertEquals(listOf("false", "release"), writes.toList())
        val seamCallers =
            appModuleFile(SOURCE)
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .sumOf { Regex("""\bsimulateReleaseDiagnosticLogcatForTest\s*\(""").findAll(it.readText()).count() }
        assertEquals("only the seam's declaration may name it in production", 1, seamCallers)
    }

    @Test
    fun disabledLocalDiagnosticsStayOutOfReleaseLogcat() {
        val dictation = appModuleSource("$SOURCE/audio/DictationDiagnostics.kt")
        val dictationRecord = dictation.objectBlock("DictationDiagnostics").functionBody("record")
        assertOnlyLogCall(dictation)
        assertTrue(dictationRecord.contains("val current = recorder"))
        assertGuardedOnlyCall(
            dictationRecord,
            "Log.i(\"WNDictation\"",
            "diagnosticLogcatAllowed(current?.isEnabled == true)",
        )

        val creation = appModuleSource("$SOURCE/diagnostics/DmCreationDiagnostics.kt")
        val creationRecord = creation.objectBlock("DmCreationDiagnostics").functionBody("record")
        assertOnlyLogCall(creation)
        assertTrue(creationRecord.contains("val recording = enabled"))
        assertGuardedOnlyCall(creationRecord, "Log.i(\"GroupCreation\"", "diagnosticLogcatAllowed(recording)")
        assertTrue(creationRecord.isGuardedBy(creationRecord.indexOf("recorder?.recordFields(context)"), "recording"))
    }

    @Test
    fun amberApprovalTraceIsDebugOnly() {
        val amber = appModuleSource("$SOURCE/amber/AmberApprovalDiagnostics.kt")
        assertOnlyLogCall(amber)
        assertGuardedOnlyCall(amber.functionBody("record"), "Log.d(", "BuildConfig.DEBUG")
    }

    @Test
    fun namedLoggersNeverHandReleaseLogcatACaughtThrowable() {
        LOGGERS.forEach { path ->
            val source = appModuleSource("$SOURCE/$path")
            assertTrue("$path has no Log call to inspect", ANDROID_LOG_CALL.containsMatchIn(source))
            assertEquals(path, emptyList<String>(), throwableLogLeaks(source))
        }
    }

    @Test
    fun logStripParserRejectsMutatedRules() {
        val exact =
            "-assumenosideeffects class android.util.Log {\n public static int v(...);\n public static int d(...);\n}"
        assertEquals(setOf("public static int v(...);", "public static int d(...);"), logStripMembers(exact))
        assertEquals(emptySet<String>(), logStripMembers("# $exact".replace("\n", "\n# ")))
        val widened = "$exact\n-assumenosideeffects class android.util.Log { public static int i(...); }"
        assertTrue("public static int i(...);" in requireNotNull(logStripMembers(widened)))
        assertNull(logStripMembers("$exact\n-assumenosideeffects class android.util.Log"))
        assertTrue(disablesOptimization("$exact\n-dontoptimize"))
        assertFalse(disablesOptimization("$exact\n# -dontoptimize"))
    }

    @Test
    fun guardParserFollowsTheGuardedBlockOrStatement() {
        val call = "Log.i(\"T\", line)"
        listOf("if (gate) $call", "if (gate) {\n  runCatching { $call }\n}", "if (gate)\n  $call").forEach { source ->
            assertTrue(source, source.isGuardedBy(source.indexOf(call), "gate"))
        }
        listOf(
            "if (gate) {}\n$call",
            "if (gate) other()\n$call",
            "if (gate) { other() }\n$call",
            "if (other) $call",
            "if (gate || debug) $call",
        ).forEach { source -> assertFalse(source, source.isGuardedBy(source.indexOf(call), "gate")) }
    }

    @Test
    fun throwableLeakScannerRejectsEveryLeakShape() {
        listOf(
            "Log.w(\"T\", \"failed\", t)",
            "Log.w(\"T\", t)",
            "Log.wtf(\"T\", t)",
            "Log.w(\"T\", \"failed \$t\")",
            "Log.w(\"T\", \"failed \${t}\")",
            "Log.w(\"T\", \"failed \${t.message}\")",
            "Log.w(\"T\", \"failed \" + t)",
            "Log.w(\"T\", Log.getStackTraceString(t))",
            "Log.w(\"T\", t.stackTraceToString())",
            "if (BuildConfig.DEBUG) other()\nLog.w(\"T\", \"failed\", t)",
        ).forEach { log -> assertEquals(log, 1, throwableLogLeaks(caught(log)).size) }
        listOf(
            "Log.w(\"T\", \"failed type=\${t.javaClass.simpleName}\")",
            "if (BuildConfig.DEBUG) Log.w(\"T\", \"failed\", t)",
            "if (BuildConfig.DEBUG) {\n    Log.w(\"T\", \"failed\", t)\n}",
        ).forEach { log -> assertEquals(log, emptyList<String>(), throwableLogLeaks(caught(log))) }
    }

    private fun caught(log: String) = "try {\n    work()\n} catch (t: Exception) {\n    $log\n}"

    private fun assertOnlyLogCall(file: String) = assertEquals(1, ANDROID_LOG_CALL.findAll(file).count())

    private fun assertGuardedOnlyCall(
        body: String,
        call: String,
        condition: String,
    ) {
        val callAt = body.indexOf(call)
        assertTrue("$call is missing", callAt >= 0)
        assertTrue("$call must sit inside if ($condition)", body.isGuardedBy(callAt, condition))
    }

    private fun String.objectBlock(name: String): String {
        val start = Regex("""\bobject\s+$name\b""").find(this)?.range?.first ?: error("Missing object $name")
        return kotlinBlockFrom(start, "object $name", searchForOpening = true)
    }

    private companion object {
        const val SOURCE = "src/main/java/dev/ipf/whitenoise/android"
        val STRIPPED_LOG_CALL = Regex("""\bLog\.(?:v|d)\s*\(""")
        val LOGGERS =
            listOf(
                "audio/DictationDiagnostics.kt",
                "diagnostics/DmCreationDiagnostics.kt",
                "amber/AmberApprovalDiagnostics.kt",
                "audio/VoiceRecorder.kt",
                "state/AuditUploadConsent.kt",
            )
    }
}
