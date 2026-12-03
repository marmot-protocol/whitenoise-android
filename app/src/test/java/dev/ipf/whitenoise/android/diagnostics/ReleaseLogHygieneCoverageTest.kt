package dev.ipf.whitenoise.android.diagnostics

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.audio.diagnosticLogcatAllowed
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Release builds strip verbose and debug logging, and the named diagnostic and audio loggers stay silent in release
 * unless the user has opted into local diagnostics, never handing Logcat a raw Throwable (#4621).
 */
class ReleaseLogHygieneCoverageTest {
    @Test
    fun releaseR8StripsVerboseAndDebugLogCalls() {
        val rules =
            appModuleSource("proguard-rules.pro")
                .lineSequence()
                .filterNot { it.trimStart().startsWith("#") }
                .joinToString("\n")
        val block =
            Regex("""(?m)^-assumenosideeffects\s+class\s+android\.util\.Log\s*\{([^}]*)\}""")
                .find(rules)
                ?.groupValues
                ?.get(1)
                ?: error("proguard-rules.pro must strip android.util.Log calls in release")
        val members = block.lines().map { it.trim().replace(Regex("""\s+"""), " ") }.filter(String::isNotEmpty)
        assertTrue(members.toString(), "public static int v(...);" in members)
        assertTrue(members.toString(), "public static int d(...);" in members)
        listOf("i", "w", "e", "wtf", "isLoggable", "println").forEach { kept ->
            assertFalse("Log.$kept must survive R8", members.any { Regex("""\b$kept\(""").containsMatchIn(it) })
        }
    }

    @Test
    fun releaseTelemetryThatMustSurviveR8LogsAtInfoOrAbove() {
        val perf = appModuleSource("$SOURCE/diagnostics/PerformanceDiagnostics.kt")
        assertFalse(STRIPPED_LOG_CALL.containsMatchIn(perf))
        val thumbnails =
            appModuleSource("$SOURCE/state/DisplayThumbnailRequest.kt").functionBody("recordDisplayThumbnailEvent")
        assertTrue(thumbnails.contains("Log.isLoggable(DISPLAY_THUMBNAIL_STATS_TAG, Log.DEBUG)"))
        assertTrue(thumbnails.contains("Log.i(DISPLAY_THUMBNAIL_STATS_TAG"))
        assertFalse(STRIPPED_LOG_CALL.containsMatchIn(thumbnails))
    }

    @Test
    fun disabledLocalDiagnosticsWriteNothingToReleaseLogcat() {
        assertFalse(diagnosticLogcatAllowed(recording = false, debugBuild = false))
        assertTrue(diagnosticLogcatAllowed(recording = true, debugBuild = false))
        assertTrue(diagnosticLogcatAllowed(recording = false, debugBuild = true))

        val dictation = appModuleSource("$SOURCE/audio/DictationDiagnostics.kt")
        val dictationRecord = dictation.objectBlock("DictationDiagnostics").functionBody("record")
        assertGatedOnlyLogCall(dictation, dictationRecord, "Log.i(\"WNDictation\"", "if (diagnosticLogcatAllowed(")

        val creation = appModuleSource("$SOURCE/diagnostics/DmCreationDiagnostics.kt")
        val creationRecord = creation.objectBlock("DmCreationDiagnostics").functionBody("record")
        assertGatedOnlyLogCall(
            creation,
            creationRecord,
            "Log.i(\"GroupCreation\"",
            "if (diagnosticLogcatAllowed(recording))",
        )
        assertTrue(creationRecord.contains("if (recording) runCatching { recorder?.recordFields(context) }"))
    }

    @Test
    fun amberApprovalTraceIsDebugOnly() {
        val amber = appModuleSource("$SOURCE/amber/AmberApprovalDiagnostics.kt")
        assertGatedOnlyLogCall(amber, amber.functionBody("record"), "Log.d(", "if (BuildConfig.DEBUG)")
    }

    @Test
    fun namedLoggersNeverHandReleaseLogcatARawThrowable() {
        LOGGERS.forEach { path ->
            val source = appModuleSource("$SOURCE/$path")
            val calls = LOG_CALL.findAll(source).toList()
            assertTrue("$path has no Log call to inspect", calls.isNotEmpty())
            calls.forEach { call ->
                val open = call.range.last
                val arguments = topLevelArguments(source.kotlinBlockFrom(open, "$path Log call", '(', ')'))
                val debugGate = source.lastIndexOf(DEBUG_GATE, open)
                val debugOnly = debugGate >= 0 && source.substring(debugGate, call.range.first).staysInsideGate()
                assertTrue(
                    "$path passes a Throwable to Log outside a debug gate: ${call.value}",
                    arguments.size <= 2 || debugOnly,
                )
            }
        }
    }

    private fun assertGatedOnlyLogCall(
        file: String,
        body: String,
        call: String,
        gate: String,
    ) {
        assertEquals("$call must be the file's only Log call", 1, LOG_CALL.findAll(file).count())
        val callAt = body.indexOf(call)
        val gateAt = body.indexOf(gate)
        assertTrue("$call is missing", callAt >= 0)
        assertTrue("$call must follow $gate", gateAt in 0 until callAt)
        assertTrue("$call escapes $gate", body.substring(gateAt + gate.length, callAt).staysInsideGate())
    }

    /** Text between a gate and a call keeps the call on the gate's line or inside the block it opens. */
    private fun String.staysInsideGate(): Boolean = '}' !in this && ('\n' !in this || '{' in this)

    private fun String.objectBlock(name: String): String {
        val start = Regex("""\bobject\s+$name\b""").find(this)?.range?.first ?: error("Missing object $name")
        return kotlinBlockFrom(start, "object $name", searchForOpening = true)
    }

    /** Splits a balanced `(...)` argument list at top-level commas, ignoring strings and nested delimiters. */
    private fun topLevelArguments(call: String): List<String> {
        val inner = call.substring(1, call.length - 1)
        val arguments = mutableListOf<String>()
        val current = StringBuilder()
        var depth = 0
        var inString = false
        var index = 0
        while (index < inner.length) {
            val char = inner[index]
            when {
                inString && char == '\\' -> {
                    current.append(char).append(inner.getOrElse(index + 1) { ' ' })
                    index += 1
                }
                char == '"' -> {
                    inString = !inString
                    current.append(char)
                }
                inString -> current.append(char)
                char in "([{" -> {
                    depth += 1
                    current.append(char)
                }
                char in ")]}" -> {
                    depth -= 1
                    current.append(char)
                }
                char == ',' && depth == 0 -> {
                    arguments += current.toString()
                    current.clear()
                }
                else -> current.append(char)
            }
            index += 1
        }
        arguments += current.toString()
        return arguments.map(String::trim).filter(String::isNotEmpty)
    }

    private companion object {
        const val SOURCE = "src/main/java/dev/ipf/whitenoise/android"
        const val DEBUG_GATE = "if (BuildConfig.DEBUG)"
        val LOG_CALL = Regex("""\bLog\.(?:v|d|i|w|e|wtf)\s*\(""")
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
