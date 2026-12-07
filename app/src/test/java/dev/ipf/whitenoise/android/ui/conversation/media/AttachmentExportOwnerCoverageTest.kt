package dev.ipf.whitenoise.android.ui.conversation.media

import android.provider.MediaStore
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.RetainedMediaUpload
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.holdAttachmentSaves
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.GROUP_A
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File

/**
 * Every explicit attachment export to MediaStore carries an owner check that runs after the bytes are written and
 * before the pending entry is published, and message Save's check fails once the conversation's account is retired.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentExportOwnerCoverageTest {
    private lateinit var outputFile: File
    private lateinit var provider: RecordingMediaProvider
    private var references: List<MediaAttachmentReferenceFfi> = emptyList()

    @Before
    fun setUp() {
        outputFile = File.createTempFile("export-owner", ".bin")
        provider = RecordingMediaProvider(outputFile, RuntimeEnvironment.getApplication().contentResolver)
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
    }

    @After
    fun tearDown() {
        ShadowContentResolver.reset()
        outputFile.delete()
    }

    /** No attachment export entry point lets a caller leave out the finalize owner check. */
    @Test
    fun attachmentExportEntryPointsRequireAnOwnerCheck() {
        val declarations =
            mediaStoreSaveSource.declarations("saveDocumentToDownloads") +
                mediaStoreSaveSource.declarations("saveAttachmentToMediaStore") +
                mediaStoreSaveSource.declarations("saveFileToDownloads") +
                mediaStoreSaveSource.declarations("publishFileToDownloads") +
                mediaStoreSaveSource.declarations("saveImageToGallery").filter { "source: AttachmentPlaintext" in it } +
                mediaStoreSaveSource.declarations("saveVideoToGallery").filter { "source: java.io.File" in it } +
                appModuleSource(LAUNCHERS).declarations("saveDocumentWithFallback")

        assertEquals(EXPECTED_OWNER_CHECKED_DECLARATIONS, declarations.size)
        declarations.forEach { declaration ->
            assertTrue(declaration, "beforePublish: () -> Unit," in declaration)
        }
    }

    /** A new export caller must be registered here with the owner check it passes; none passes an empty check. */
    @Test
    fun everyAttachmentExportCallerPassesItsOwnerCheck() {
        val root = appModuleFile(MAIN_ROOT)
        val callers =
            root
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { file ->
                    // A plain substring check skips most sources before the regex runs over them.
                    val text = file.readText()
                    EXPORT_ENTRY_POINTS.any { it in text } && EXPORT_CALL.containsMatchIn(text)
                }.map { it.relativeTo(root).invariantSeparatorsPath }
                .filterNot { it in EXPORT_PLUMBING }
                .toSet()

        assertEquals(OWNER_CHECKS.keys + PROFILE_IMAGE_CALLERS, callers)
        OWNER_CHECKS.forEach { (path, ownerCheck) ->
            val source = appModuleSource("$MAIN_ROOT/$path")
            assertTrue("$path must pass $ownerCheck", ownerCheck in source)
            assertTrue("$path must not pass an empty owner check", EMPTY_OWNER_CHECK !in source)
            assertTrue("$path must let Sign Out & Wipe settle its Save", SETTLED_SAVES.any { it in source })
        }
        PROFILE_IMAGE_CALLERS.forEach { path ->
            val calls = EXPORT_CALL.findAll(appModuleSource("$MAIN_ROOT/$path"))
            assertTrue(
                "$path saves only public profile image bytes",
                calls.all { it.groupValues[1] == "saveImageToGallery" },
            )
        }
    }

    /** Sign Out & Wipe holds the account's Saves from before its first wipe phase until it finishes. */
    @Test
    fun signOutAndWipeHoldsSavesForTheWholeWipe() {
        val appState = appModuleSource("$MAIN_ROOT/state/AppState.kt")
        val wipe = appState.substringAfter("fun signOutAndWipeActiveAccountLocked(")
        assertTrue(WIPE_HOLD in wipe.substringBefore("\n    }\n"))
    }

    /** Sign Out & Wipe retiring the account while message Save writes removes the pending entry. */
    @Test
    fun accountTeardownWhileWritingDeletesThePendingEntry() =
        runTest {
            val controller = controllerWithOwnImage()

            val failure =
                saveWhileWriting(controller) { controller.closeLiveSubscriptionsForAccountTeardown(ACCOUNT_REF) }

            assertTrue(failure is CancellationException)
            assertNull("the entry must never be published", provider.updatedValues)
            assertEquals(1, provider.deleteCount)
        }

    /** Removing the conversation's account from the device while message Save writes removes the pending entry. */
    @Test
    fun accountRemovalWhileWritingDeletesThePendingEntry() =
        runTest {
            val controller = controllerWithOwnImage()

            val failure =
                saveWhileWriting(controller) {
                    controller.appState.publishRefreshedAccountList(Result.success(emptyList()))
                }

            assertTrue(failure is CancellationException)
            assertNull("the entry must never be published", provider.updatedValues)
            assertEquals(1, provider.deleteCount)
        }

    /**
     * Sign Out & Wipe settling the account's Saves keeps the attachment already published, cancels the one still
     * writing and returns only once that Save has deleted its pending entry.
     */
    @Test
    fun wipeSettlementCancelsTheSaveStillWritingBeforeItReturns() =
        runBlocking {
            val controller = controllerWithOwnImage(count = 2)
            var settlement: Job? = null
            var deletesWhenSettled = -1

            val failure =
                saveWhileWriting(controller, holdWhen = { provider.updatedValues != null }) {
                    settlement =
                        launch(Dispatchers.Default) {
                            holdAttachmentSaves(ACCOUNT_REF) { deletesWhenSettled = provider.deleteCount }
                        }
                    delay(SETTLE_HOLD_MS)
                    assertTrue("settling must wait for the Save still writing", checkNotNull(settlement).isActive)
                }
            checkNotNull(settlement).join()

            assertTrue(failure is CancellationException)
            assertEquals(0, provider.updatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
            assertEquals("the pending entry is gone before settling returns", 1, deletesWhenSettled)
            assertEquals(1, provider.deleteCount)
        }

    /** A batch keeps the attachments it already published and stops at the one the retirement interrupts. */
    @Test
    fun accountTeardownKeepsCompletedSavesAndCancelsTheRest() =
        runTest {
            val controller = controllerWithOwnImage(count = 2)

            val failure =
                saveWhileWriting(controller, holdWhen = { provider.updatedValues != null }) {
                    controller.closeLiveSubscriptionsForAccountTeardown(ACCOUNT_REF)
                }

            assertTrue(failure is CancellationException)
            assertEquals(0, provider.updatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
            assertEquals(1, provider.deleteCount)
        }

    /**
     * The check follows the conversation's own account, not the active one, so a save keeps going while another
     * account is in front and an account-list refresh that still lists the account lands mid-write.
     */
    @Test
    fun anotherActiveAccountAndARefreshThatKeepsTheAccountStillPublish() =
        runTest {
            val accounts =
                listOf(testAccount(ACCOUNT_REF, ACCOUNT_HEX), testAccount(OTHER_ACCOUNT_REF, OTHER_ACCOUNT_HEX))
            val appState = emptyAppState(accounts = accounts, activeAccountRef = OTHER_ACCOUNT_REF)
            val controller = controllerWithOwnImage(appState = appState, accountRef = ACCOUNT_REF)

            val failure =
                saveWhileWriting(controller) {
                    appState.publishRefreshedAccountList(Result.success(accounts.reversed()))
                }

            assertNull(failure)
            assertEquals(0, provider.updatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
            assertEquals(0, provider.deleteCount)
        }

    /** An uninterrupted message Save publishes its entry. */
    @Test
    fun currentAccountPublishes() =
        runTest {
            val controller = controllerWithOwnImage()

            val failure = saveWhileWriting(controller) {}

            assertNull(failure)
            assertNotNull(provider.insertedValues)
            assertEquals(0, provider.updatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
            assertEquals(0, provider.deleteCount)
        }

    /** Starts message Save, runs [whileWriting] once a held write begins, then lets the copy finish. */
    private suspend fun CoroutineScope.saveWhileWriting(
        controller: ConversationController,
        holdWhen: () -> Boolean = { true },
        whileWriting: suspend () -> Unit,
    ): Throwable? {
        val barrier = MediaStoreWriteBarrier()
        provider.onWrite = { if (holdWhen()) barrier.hold() }
        var failure: Throwable? = null
        val save =
            launch(Dispatchers.Default) {
                failure =
                    runCatching {
                        val summary =
                            saveMessageMediaAttachments(
                                context = RuntimeEnvironment.getApplication(),
                                controller = controller,
                                messageIdHex = MESSAGE_ID,
                                attachments = references.withIndex().toList(),
                                mine = true,
                            )
                        check(summary.savedCount == summary.totalCount) { "save failed: ${summary.firstFailure}" }
                    }.exceptionOrNull()
            }
        barrier.awaitWriting()
        try {
            whileWriting()
        } finally {
            barrier.release()
        }
        save.join()
        return failure
    }

    /** A conversation on [ACCOUNT_REF] whose own pending send retains [count] images, so Save needs no download. */
    private fun controllerWithOwnImage(
        count: Int = 1,
        appState: WhiteNoiseAppState = emptyAppState(),
        accountRef: String? = null,
    ): ConversationController {
        val controller =
            ConversationController(appState = appState, initialGroup = group(GROUP_A), accountRefOverride = accountRef)
        references = (0 until count).map { reference("photo-$it.png") }
        controller.retainedMediaUploads.put(
            "msg:$MESSAGE_ID",
            RetainedMediaUpload(
                references.map { PendingAttachment(PAYLOAD, "image/png", it.fileName) },
                caption = null,
            ),
        )
        return controller
    }

    private fun reference(fileName: String) =
        MediaAttachmentReferenceFfi(
            locators = listOf(MediaLocatorFfi("blossom-v1", "https://media.example/$fileName")),
            ciphertextSha256 = "a".repeat(64),
            plaintextSha256 = "b".repeat(64),
            nonceHex = "c".repeat(24),
            fileName = fileName,
            mediaType = "image/png",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 1uL,
            dim = null,
            thumbhash = null,
        )

    /** Each declaration's parameter list, from `fun name(` to its closing `)`. */
    private fun String.declarations(name: String): List<String> =
        Regex("""\bfun\s+${Regex.escape(name)}\s*\(""")
            .findAll(this)
            .map { match ->
                val open = match.range.last
                var depth = 0
                var index = open
                do {
                    when (this[index]) {
                        '(' -> depth += 1
                        ')' -> depth -= 1
                    }
                    index += 1
                } while (depth > 0)
                substring(match.range.first, index)
            }.toList()

    private val mediaStoreSaveSource by lazy { appModuleSource(MEDIA_STORE_SAVE) }

    private companion object {
        const val MAIN_ROOT = "src/main/java/dev/ipf/whitenoise/android"
        const val MEDIA_STORE_SAVE = "$MAIN_ROOT/ui/conversation/media/MediaStoreSave.kt"
        const val LAUNCHERS = "$MAIN_ROOT/ui/conversation/media/AttachmentPlatformLaunchers.kt"
        const val EXPECTED_OWNER_CHECKED_DECLARATIONS = 7
        const val EMPTY_OWNER_CHECK = "beforePublish = {}"
        val SETTLED_SAVES = listOf("trackAttachmentSave(", "launchAttachmentSave(")
        const val SETTLE_HOLD_MS = 200L
        const val WIPE_HOLD = "holdAttachmentSaves(wipedRef) { finishRevokedAccountWipe("
        const val MESSAGE_ID = "msg-own-image"
        const val OTHER_ACCOUNT_REF = "bob"
        val OTHER_ACCOUNT_HEX = "b0".repeat(32)
        val PAYLOAD = "own image bytes".toByteArray()

        /** Export entry points that publish a MediaStore entry. */
        val EXPORT_ENTRY_POINTS =
            listOf(
                "saveDocumentToDownloads",
                "saveDocumentWithFallback",
                "saveAttachmentToMediaStore",
                "saveImageToGallery",
                "saveVideoToGallery",
            )

        /** A call, not a declaration, of an export entry point. */
        val EXPORT_CALL = Regex("""(?<!fun )\b(${EXPORT_ENTRY_POINTS.joinToString("|")})\(""")

        /** The publisher itself, which threads each caller's check through to the finalize boundary. */
        val EXPORT_PLUMBING =
            setOf("ui/conversation/media/MediaStoreSave.kt", "ui/conversation/media/AttachmentPlatformLaunchers.kt")

        /** Each attachment export caller and the owner check it passes as `beforePublish`. */
        val OWNER_CHECKS =
            mapOf(
                "ui/conversation/media/MessageAttachmentSave.kt" to "controller.attachmentExportOwnerCheck()",
                "ui/medialibrary/MediaLibraryFileSave.kt" to "controller.attachmentExportOwnerCheck()",
                "ui/conversation/media/TextAttachmentNativeActions.kt" to "beforePublish = beforePublish",
                "ui/conversation/media/MediaViewer.kt" to "requireExportPageOwner(selected, controller)",
                "ui/conversation/share/ReceivedContactActions.kt" to "if (!ownerCurrent()) throw CancellationException",
            )

        /** Public profile pictures and QR cards the user is viewing, with no attachment source or account owner. */
        val PROFILE_IMAGE_CALLERS = setOf("ui/profile/AvatarViewer.kt", "ui/profile/ProfileQrGallerySave.kt")
    }
}
