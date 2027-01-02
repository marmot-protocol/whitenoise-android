package dev.ipf.whitenoise.android.media

import dev.ipf.whitenoise.android.appModuleSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the attachment handoff security boundary (#5817):
 * - `file_paths.xml` must never expose `Marmot/accounts/`; its only `<files-path>` is the outgoing-media folder.
 * - `AttachmentHandoffProvider` must remain non-exported with URI grants enabled and read-only enforcement.
 * - `AttachmentHandoffCoordinator` must shield native open/release from caller coroutine cancellation and
 *   route cancellation to `control.cancel()` while bounding dispatched lease bytes.
 */
class AttachmentHandoffSecurityCoverageTest {
    /** Guards that the one `<files-path>` stays on outgoing media and no account directory is exposed. */
    @Test
    fun filePathsNeverExposesMarmotAccountsOrAWiderFilesPath() {
        val filePaths = appModuleSource("src/main/res/xml/file_paths.xml")
        assertEquals(
            "file_paths.xml may expose only the outgoing-media folder outside the cache",
            listOf("""<files-path name="outgoing_media" path="../no_backup/outgoing_media/" />"""),
            Regex("<(?:root-path|files-path|external[a-z-]*path)[^>]*>").findAll(filePaths).map { it.value }.toList(),
        )
        assertFalse("file_paths.xml must never reference Marmot/accounts", "Marmot" in filePaths)
        assertFalse("file_paths.xml must never reference accounts/", "accounts" in filePaths)
    }

    /** Guards that the manifest and provider enforce non-exported opaque-token read-only serving. */
    @Test
    fun manifestAndProviderEnforceOpaqueTokenReadOnlyHandoffContract() {
        val manifest = appModuleSource("src/main/AndroidManifest.xml")
        assertTrue("android:name=\".media.AttachmentHandoffProvider\"" in manifest)
        assertTrue("android:authorities=\"\${applicationId}.attachment-handoff\"" in manifest)
        val providerBlock =
            manifest
                .substringAfter("android:name=\".media.AttachmentHandoffProvider\"")
                .substringBefore("/>")
        assertTrue("android:exported=\"false\"" in providerBlock)
        assertTrue("android:grantUriPermissions=\"true\"" in providerBlock)

        val provider = appModuleSource("src/main/java/dev/ipf/whitenoise/android/media/AttachmentHandoffProvider.kt")
        assertTrue("ParcelFileDescriptor.MODE_READ_ONLY" in provider)
        assertTrue("PushWakeRecoveryStart.providerAsked()" in provider)
        assertTrue("if (mode != \"r\") throw SecurityException" in provider)
    }

    /** Guards that coordinator open/release shielding and lifecycle cleanup hooks remain wired. */
    @Test
    fun coordinatorShieldsNativeOpenAndReleaseAndWiresLifecycleCleanups() {
        val coordinator =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AttachmentHandoffCoordinator.kt")
        assertTrue("coordinatorScope.async(ioDispatcher, start = CoroutineStart.LAZY)" in coordinator)
        assertTrue("inFlight.cancel()" in coordinator)
        assertTrue("NonCancellable + ioDispatcher" in coordinator)
        assertTrue("selectDispatchedEvictionsLocked(" in coordinator)

        val switchSnapshot =
            appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AccountSwitchPickerSnapshot.kt")
        assertTrue("attachmentHandoffs.retireAccountsExcept(preserveRetainedAccountRef)" in switchSnapshot)
        assertTrue("attachmentHandoffs.retireAccountsExcept(newAccountRef)" in switchSnapshot)

        val appState = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppState.kt")
        assertTrue("clearStateForCreatedIdentity(summary.label)" in appState)

        val groupRemoval = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/GroupLocalRemoval.kt")
        assertTrue("attachmentHandoffs.retireGroupAndAwait(account, groupIdHex)" in groupRemoval)

        val acquisition =
            appModuleSource(
                "src/main/java/dev/ipf/whitenoise/android/ui/conversation/media/AttachmentHandoffAcquisition.kt",
            )
        assertTrue("authoritativeVisualMediaReference(" in acquisition)

        val mediaWipe = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AppStateMediaWipe.kt")
        assertTrue("attachmentHandoffs.fenceAccount(accountRef)" in mediaWipe)
        assertTrue("attachmentHandoffs.retireAccountAndAwait(" in mediaWipe)
        assertTrue("val mediaWiped = wipeDecryptedMediaFromDisk() == null" in mediaWipe)

        val erase = appModuleSource("src/main/java/dev/ipf/whitenoise/android/state/AndroidAppDataErase.kt")
        assertTrue("AttachmentHandoffRuntime.retireAll(context)" in erase)
    }
}
