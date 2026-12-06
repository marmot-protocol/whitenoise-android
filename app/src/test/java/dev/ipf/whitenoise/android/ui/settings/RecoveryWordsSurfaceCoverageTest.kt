package dev.ipf.whitenoise.android.ui.settings

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Invariant gate: recovery words are never shown or typed outside the secret-surface protections. */
class RecoveryWordsSurfaceCoverageTest {
    private val dir = "src/main/java/dev/ipf/whitenoise/android/ui/settings/"

    /** The History backups content, which hosts both the words and the restore input, protects its host view. */
    @Test
    fun historyBackupsContentProtectsTheHostView() {
        val body = appModuleSource(dir + "HistoryBackupsScreen.kt").functionBody("HistoryBackupsContent")
        assertTrue("SecretSurfaceProtection()" in body)
        assertTrue(body.indexOf("SecretSurfaceProtection()") < body.indexOf("RecoveryWordsSetupContent("))
    }

    /** Every recovery-words input is a secure, obscured field, never the plain text field. */
    @Test
    fun recoveryWordsInputIsAnObscuredSecureField() {
        val body = appModuleSource(dir + "HistoryBackupsSetup.kt").functionBody("RecoveryWordsInput")
        assertTrue("WhiteNoiseSecureTextField(" in body)
        assertFalse("TextObfuscationMode.Visible" in body)
        assertFalse("WhiteNoiseTextField(" in body)
    }
}
