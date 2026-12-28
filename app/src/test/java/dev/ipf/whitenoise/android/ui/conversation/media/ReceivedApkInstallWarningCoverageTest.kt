package dev.ipf.whitenoise.android.ui.conversation.media

import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainKotlinFiles
import dev.ipf.whitenoise.android.mainSourceFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A received APK reaches the system installer only after the reader confirms the install warning. Only the warning
 * starts the durable installer handoff, a received APK tap opens the warning before any in-app reader, so a `.apk`
 * labelled as text cannot reach the installer through the reader's Open externally action, and screens outside a
 * chat (Shared Media, the attachment library) open files through the warned opener.
 */
class ReceivedApkInstallWarningCoverageTest {
    /** Missing and removed rows use a download-only action in both file libraries. */
    @Test fun missingLibraryDocumentsReadmitTheSourceWithoutOpening() {
        val library = appModuleSource("$MAIN/$SHARED_MEDIA_LIBRARY")
        val row = library.functionBody("FileLibraryRow")
        assertTrue("handleLibraryFileTap(" in row)
        val downloads = appModuleSource("$MAIN/$LIBRARY_FILE_DOWNLOAD")
        val tap = downloads.functionBody("handleLibraryFileTap")
        assertTrue("downloadLibraryFile(" in tap)
        val global = appModuleSource("$MAIN/$GLOBAL_OPENERS").functionBody("openDocument")
        assertTrue("if (missing != null)" in global)
        assertTrue("downloadLibraryFile(context, controller, message, index, reference)" in global)
        assertTrue(global.indexOf("downloadLibraryFile(") < global.indexOf("openFile("))

        val download = downloads.functionBody("downloadLibraryFile")
        assertTrue("requireVerification = true," in download)
        assertTrue("retryRemovedLibraryDownload(" in download)
        assertTrue("readmitRemovedLibraryDocument(messageIdHex, attachmentIndex, ticket)" in download)
        assertFalse("openAttachment(" in download || "openFile(" in download)
    }

    @Test fun onlyTheInstallWarningStartsTheInstallerHandoff() {
        val root = mainSourceFile()
        val callers =
            mainKotlinFiles()
                .filter { file ->
                    file.readText().lines().any { line ->
                        HANDOFF_CALL in line && "fun ConversationController.$HANDOFF_CALL" !in line
                    }
                }.map { it.relativeTo(root).invariantSeparatorsPath }
                .toSortedSet()
        assertEquals(sortedSetOf(WARNING), callers)
    }

    /** The raw opener can launch the installer, so each screen that holds one has a recorded reason. */
    @Test fun everyRawAttachmentOpenerIsBehindTheWarning() {
        val root = mainSourceFile()
        val holders =
            mainKotlinFiles()
                .filter { file -> RAW_OPENER in file.readText() }
                .map { it.relativeTo(root).invariantSeparatorsPath }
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

    /** Every ordinary external open checks the confirmation policy before dispatching `ACTION_VIEW`. */
    @Test fun everyExternalAttachmentOpenChecksConfirmationPolicy() {
        val root = mainSourceFile()
        val externalOpenCallers =
            mainKotlinFiles()
                .filter { file ->
                    file.readText().lines().any { line ->
                        "openAttachmentExternally(" in line && "fun openAttachmentExternally(" !in line
                    }
                }.map { it.relativeTo(root).invariantSeparatorsPath }
                .toSortedSet()
        assertEquals(sortedSetOf(LAUNCHERS), externalOpenCallers)
        val launchers = appModuleSource("$MAIN/$LAUNCHERS")
        assertTrue("rememberExternalAttachmentOpenConfirmation()" in launchers)
        assertTrue("val decision = confirmExternalOpen(source, mediaType, fileName, dispatchGuard)" in launchers)
        assertTrue("if (decision == OpenDecision.Cancel)" in launchers)
        assertTrue("decision == OpenDecision.OpenAndRemember && result == OpenAttachmentResult.Opened" in launchers)
        val confirmation = appModuleSource("$MAIN/$EXTERNAL_CONFIRMATION")
        assertTrue("source.documentVerification" in confirmation)
        assertTrue("canOpenDocument(requestedInstaller = false)" in confirmation)
        assertTrue("verification?.exportMime" in confirmation)
        assertTrue("AttachmentPlaintextCache.protectPublicationFile(source)" in confirmation)
        val externalOpen = appModuleSource("$MAIN/$EXTERNAL_OPEN")
        val documentMaterialization = appModuleSource("$MAIN/$DOCUMENT_MATERIALIZATION")
        assertTrue("if (requireVerification && verification == null)" in documentMaterialization)
        assertTrue("source.requireDocumentVerification(requireVerification)" in documentMaterialization)
        assertTrue("documentMaterializationFlightKey(file, requireVerification)" in documentMaterialization)
        val fileAccess = appModuleSource("$MAIN/$FILE_ACCESS")
        assertTrue("requireVerification: Boolean = retained == null," in fileAccess)
        assertTrue("requireVerification = requireVerification," in fileAccess)
        val installerHandoff = appModuleSource("$MAIN/$INSTALLER_HANDOFF")
        assertTrue("requireVerification = true," in installerHandoff)
        val resolver = appModuleSource("$MAIN/$RESOLVER")
        assertTrue("retainedAsset(request)?.verification" in resolver)
        val messageSave = appModuleSource("$MAIN/$MESSAGE_SAVE")
        assertTrue("requireVerification = false," in messageSave)
        val textSave = appModuleSource("$MAIN/$TEXT_SAVE")
        assertTrue("requireVerification = false," in textSave)
        val globalOpeners = appModuleSource("$MAIN/$GLOBAL_OPENERS")
        assertTrue("captureAttachmentRemovalFence(" in globalOpeners)
        val sharedMediaOpen = appModuleSource("$MAIN/$SHARED_MEDIA_SAVE")
        assertTrue("captureAttachmentRemovalFence(" in sharedMediaOpen)
        assertTrue("AttachmentCachePublication.addMessageFenceListener" in confirmation)
        assertTrue("dispatchGuard?.allowsDispatch() == false" in externalOpen)
    }

    private companion object {
        const val MAIN = "src/main/java/dev/ipf/whitenoise/android"
        const val HANDOFF_CALL = "requestAttachmentInstallerHandoff("
        const val LAUNCHERS = "ui/conversation/media/AttachmentPlatformLaunchers.kt"
        const val EXTERNAL_CONFIRMATION = "ui/conversation/media/ExternalAttachmentOpenConfirmation.kt"
        const val EXTERNAL_OPEN = "ui/conversation/media/AttachmentExternalOpen.kt"
        const val DOCUMENT_MATERIALIZATION = "ui/conversation/media/AttachmentDocumentMaterialization.kt"
        const val FILE_ACCESS = "ui/conversation/media/MediaFileAccess.kt"
        const val INSTALLER_HANDOFF = "ui/conversation/media/AttachmentInstallerHandoffEffect.kt"
        const val RESOLVER = "state/AttachmentPlaintextResolver.kt"
        const val MESSAGE_SAVE = "ui/conversation/media/MessageAttachmentSave.kt"
        const val TEXT_SAVE = "ui/conversation/media/TextAttachmentNativeActions.kt"
        const val GLOBAL_OPENERS = "ui/chats/GlobalAttachmentOpeners.kt"
        const val SHARED_MEDIA_LIBRARY = "ui/medialibrary/MediaLibrary.kt"
        const val LIBRARY_FILE_DOWNLOAD = "ui/medialibrary/MediaLibraryFileDownload.kt"
        const val SHARED_MEDIA_SAVE = "ui/medialibrary/MediaLibraryFileSave.kt"
        const val WARNING = "ui/conversation/media/ReceivedApkInstallConfirmation.kt"
        const val BUBBLE = "ui/conversation/media/MediaFileBubble.kt"
        const val RAW_OPENER = "rememberAttachmentOpener()"

        /** Screens outside a chat use `rememberInstallWarningAttachmentOpener` instead. */
        val RAW_OPENER_HOLDERS =
            mapOf(
                LAUNCHERS to "defines the raw opener",
                WARNING to "wraps it behind the install warning",
                INSTALLER_HANDOFF to "runs only after the warning's handoff",
                BUBBLE to "routes received APKs to the warning first; only the reader's own APKs open directly",
            )
    }
}
