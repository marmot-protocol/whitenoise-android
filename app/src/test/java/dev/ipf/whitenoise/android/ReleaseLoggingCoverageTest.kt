package dev.ipf.whitenoise.android

import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseLoggingCoverageTest {
    @Test
    fun releaseShrinkerStripsVerboseAndDebugLogs() {
        val rules = appModuleSource("proguard-rules.pro")
        val strip =
            Regex("""-assumenosideeffects\s+class\s+android\.util\.Log\s*\{([^}]*)\}""")
                .find(rules)
                ?.groupValues
                ?.get(1)
                .orEmpty()

        assertTrue("R8 must strip Log.v in release builds", Regex("""static\s+int\s+v\(\.\.\.\);""") in strip)
        assertTrue("R8 must strip Log.d in release builds", Regex("""static\s+int\s+d\(\.\.\.\);""") in strip)
    }

    @Test
    fun localDiagnosticsReachLogcatOnlyWhileTurnedOn() {
        val gated = "if (enabled || BuildConfig.DEBUG)"
        val dictation =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/audio/DictationDiagnostics.kt")
                .functionBody("record")
        val groupCreation =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/diagnostics/DmCreationDiagnostics.kt")
                .substringAfter("internal object DmCreationDiagnostics")
                .functionBody("record")

        assertTrue(
            "dictation diagnostics must gate their Logcat line",
            dictation.indexOf(gated) in 0 until dictation.indexOf("Log.i("),
        )
        assertTrue(
            "group creation diagnostics must gate their Logcat line",
            groupCreation.indexOf(gated) in 0 until groupCreation.indexOf("Log.i("),
        )
    }

    @Test
    fun releaseWarningsLeaveOutExceptionDetails() {
        val recorder = appModuleSource("src/main/java/dev/ipf/whitenoise/android/audio/VoiceRecorder.kt")
        val consent = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AuditUploadConsent.kt")

        assertTrue(
            "the recorder warning must pass its exception only in debug builds",
            "discarding partial recording\", t.takeIf { BuildConfig.DEBUG })" in recorder,
        )
        assertTrue(
            "the diagnostics cleanup warning must pass its exception only in debug builds",
            "val detail = failure.takeIf { BuildConfig.DEBUG }" in consent &&
                "retrying at next start\", detail)" in consent,
        )
    }
}
