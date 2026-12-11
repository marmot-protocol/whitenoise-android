package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A received APK reaches the system installer only after the reader confirms the install warning. Only the warning
 * starts the durable installer handoff, and a received APK tap opens the warning before any in-app reader, so a
 * `.apk` labelled as text cannot reach the installer through the reader's Open externally action.
 */
class ReceivedApkInstallWarningCoverageTest {
    @Test fun onlyTheInstallWarningStartsTheInstallerHandoff() {
        val callers =
            appModuleFile(MAIN)
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { file ->
                    file.readText().lines().any { line ->
                        HANDOFF_CALL in line && "fun ConversationController.$HANDOFF_CALL" !in line
                    }
                }
                .map { it.relativeTo(appModuleFile(MAIN)).invariantSeparatorsPath }
                .toSortedSet()
        assertEquals(sortedSetOf(WARNING), callers)
    }

    @Test fun aReceivedApkTapOpensTheWarningBeforeAnyReader() {
        val bubble = appModuleSource("$MAIN/$BUBBLE").replace(Regex("\\s+"), " ")
        val warning = bubble.indexOf("else if (usesDurableInstallerHandoff) {")
        val reader = bubble.indexOf("else if (documentKind != null || textCandidate != null) {")
        assertTrue("$BUBBLE must branch on received APKs", warning >= 0 && reader >= 0)
        assertTrue("Received APKs must open the warning before any reader", warning < reader)
        assertTrue(
            "The APK branch must open the warning",
            "{ // Before the readers: a text-labelled .apk must not reach Open externally. " +
                "apkInstallConfirmation.visible = true }" in bubble,
        )
        assertTrue("ReceivedApkInstallConfirmation(apkInstallConfirmation," in bubble)
    }

    private companion object {
        const val MAIN = "src/main/java/dev/ipf/whitenoise/android"
        const val HANDOFF_CALL = "requestAttachmentInstallerHandoff("
        const val WARNING = "ui/conversation/media/ReceivedApkInstallConfirmation.kt"
        const val BUBBLE = "ui/conversation/media/MediaFileBubble.kt"
    }
}
