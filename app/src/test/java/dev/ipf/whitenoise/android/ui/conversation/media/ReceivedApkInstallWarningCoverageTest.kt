package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A received APK reaches the system installer only after the reader confirms the install warning. Only the warning
 * starts the durable installer handoff, a received APK tap opens the warning before any in-app reader, so a `.apk`
 * labelled as text cannot reach the installer through the reader's Open externally action, and screens outside a
 * chat (Shared Media, the attachment library) open files through the warned opener.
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

    /** The raw opener can launch the installer, so each screen that holds one has a recorded reason. */
    @Test fun everyRawAttachmentOpenerIsBehindTheWarning() {
        val holders =
            appModuleFile(MAIN)
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { file -> RAW_OPENER in file.readText() }
                .map { it.relativeTo(appModuleFile(MAIN)).invariantSeparatorsPath }
                .toSortedSet()
        assertEquals(RAW_OPENER_HOLDERS.keys.toSortedSet(), holders)
        val warned = appModuleSource("$MAIN/$WARNING")
        assertTrue("fun rememberInstallWarningAttachmentOpener(" in warned)
        assertTrue("isAndroidPackageOpenCandidate(mediaType, fileName)" in warned)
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
        const val RAW_OPENER = "rememberAttachmentOpener()"

        /** Screens outside a chat use `rememberInstallWarningAttachmentOpener` instead. */
        val RAW_OPENER_HOLDERS =
            mapOf(
                "ui/conversation/media/AttachmentPlatformLaunchers.kt" to "defines the raw opener",
                WARNING to "wraps it behind the install warning",
                "ui/conversation/media/AttachmentInstallerHandoffEffect.kt" to "runs only after the warning's handoff",
                BUBBLE to "routes received APKs to the warning first; only the reader's own APKs open directly",
            )
    }
}
