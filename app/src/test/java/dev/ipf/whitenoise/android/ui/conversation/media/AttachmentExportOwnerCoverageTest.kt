package dev.ipf.whitenoise.android.ui.conversation.media

import android.provider.MediaStore
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import dev.ipf.whitenoise.android.state.AttachmentSaveSettlement
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.RetainedMediaUpload
import dev.ipf.whitenoise.android.state.SignOutCompletion
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.holdAttachmentSaves
import dev.ipf.whitenoise.android.state.installSignOutRuntime
import dev.ipf.whitenoise.android.state.runMainLooperTest
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.GROUP_A
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.io.File
import java.io.IOException

/**
 * Every explicit attachment export to MediaStore carries an owner check that runs after the bytes are written and
 * before the pending entry is published, and message Save's check fails once the conversation's account is retired.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentExportOwnerCoverageTest {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()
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

    /** The library and viewer save through the app-scoped launcher, never in a scope that closes with the screen. */
    @Test
    fun screenSavesOutliveTheirScreen() {
        SCREEN_SAVES.forEach { path ->
            val source = appModuleSource("$MAIN_ROOT/$path")
            assertTrue("$path must save through the app-scoped launcher", "controller.launchAttachmentSave(" in source)
            SCREEN_SCOPES.forEach { scope -> assertTrue("$path must not save in $scope", scope !in source) }
        }
        val launcher = appModuleSource(SAVE_LAUNCHER).substringAfter("fun ConversationController.launchAttachmentSave(")
        LAUNCHER_STEPS.forEach { step -> assertTrue("a screen's Save must use $step", step in launcher) }
    }

    @Test
    fun signOutAndWipeHoldsSavesForTheWholeWipe() {
        val appState = appModuleSource("$MAIN_ROOT/state/AppState.kt")
        val wipe = appState.substringAfter("fun signOutAndWipeActiveAccountLocked(")
        assertTrue(WIPE_HOLD in wipe.substringBefore("\n    }\n"))
    }

    /** Sign out stops saves only once it owns its cleanup, so a refused or cancelled one leaves them running. */
    @Test
    fun signOutHoldsSavesFromItsAdmissionToItsEnd() {
        val appState = appModuleSource("$MAIN_ROOT/state/AppState.kt")
        val signOut = appState.substringAfter("fun finishRevokedAccountSignOut(").substringBefore("\n    }\n")
        assertTrue(SIGN_OUT_ADMISSION in signOut.substringBefore(SIGN_OUT_HOLD, missingDelimiterValue = ""))
    }

    @Test
    fun signOutWhileWritingDeletesThePendingEntryBeforeTheNativeSignOut() =
        runMainLooperTest {
            val controller = controllerWithOwnImage()
            val appState = controller.appState
            var deletedAtSignOut = -1
            appState.installSignOutRuntime { deletedAtSignOut = provider.deleteCount }
            val signOut = async(Dispatchers.Main, CoroutineStart.LAZY) { appState.signOutActiveAccount() }

            val failure =
                saveWhileWriting(controller) {
                    signOut.start()
                    while (!signOut.isCompleted && !AttachmentSaveSettlement.isSettling(ACCOUNT_REF)) delay(1)
                }

            assertEquals(SignOutCompletion.Complete, signOut.await())
            assertTrue("Sign out must cancel the Save still writing", failure is CancellationException)
            assertNull("the entry must never be published", provider.updatedValues)
            assertEquals("the pending entry is gone before the native sign-out", 1, deletedAtSignOut)
        }

    /** Sign out waits for the chunk being written, not for the rest of a large copy. */
    @Test
    fun signOutDuringALargeCopyWritesNoFurtherChunk() =
        runMainLooperTest {
            val controller = controllerWithOwnImage(payload = LARGE_PAYLOAD)
            val appState = controller.appState
            var deletedAtSignOut = -1
            appState.installSignOutRuntime { deletedAtSignOut = provider.deleteCount }
            val signOut = async(Dispatchers.Main, CoroutineStart.LAZY) { appState.signOutActiveAccount() }

            val failure =
                saveWhileWriting(controller) {
                    signOut.start()
                    while (!signOut.isCompleted && !AttachmentSaveSettlement.isSettling(ACCOUNT_REF)) delay(1)
                }

            assertEquals(SignOutCompletion.Complete, signOut.await())
            assertTrue("Sign out must cancel the Save still writing", failure is CancellationException)
            assertStoppedAfterOneChunk()
            assertEquals("the pending entry is gone before the native sign-out", 1, deletedAtSignOut)
        }

    /** Files, videos and images all stop between chunks, whether they come from a private file or from memory. */
    @Test
    fun everyLargeCopyStopsAtTheNextChunkOnceItsOwnerCheckFails() {
        val context = RuntimeEnvironment.getApplication()
        val source = File.createTempFile("large-export", ".bin").apply { writeBytes(LARGE_PAYLOAD) }
        val bytes = AttachmentPlaintext.Bytes(LARGE_PAYLOAD)
        val stop = { throw CancellationException("the save was stopped") }
        val copies =
            mapOf<String, () -> Boolean>(
                "file" to { saveDocumentToDownloads(context, source, "large.bin", "application/pdf", stop) },
                "video" to { saveVideoToGallery(context, source, "large.mp4", "video/mp4", stop) },
                "image" to { saveAttachmentToMediaStore(context, bytes, "large.png", "image/png", stop) },
            )
        try {
            copies.entries.forEachIndexed { index, (kind, copy) ->
                val failure = runCatching { copy() }.exceptionOrNull()
                assertTrue("a stopped $kind copy ends as cancelled: $failure", failure is CancellationException)
                assertStoppedAfterOneChunk(copies = index + 1)
            }
        } finally {
            source.delete()
        }
    }

    /** The account stays listed after Sign out, so the list alone must retire a Save that nothing cancelled. */
    @Test
    fun anAccountListedAsSignedOutWhileWritingDeletesThePendingEntry() =
        runTest {
            val controller = controllerWithOwnImage()

            val failure =
                saveWhileWriting(controller) {
                    val signedOut = testAccount(ACCOUNT_REF, ACCOUNT_HEX).copy(signedOut = true)
                    controller.appState.publishRefreshedAccountList(Result.success(listOf(signedOut)))
                }

            assertTrue(failure is CancellationException)
            assertNull("the entry must never be published", provider.updatedValues)
            assertEquals(1, provider.deleteCount)
        }

    /** A Sign out cancelled while it still waits for its locks has changed nothing, so the Save finishes. */
    @Test
    fun signOutCancelledBeforeItIsAdmittedLeavesTheSaveRunning() =
        runMainLooperTest {
            val controller = controllerWithOwnImage()
            val appState = controller.appState
            val delivery = appState.notificationDelivery
            var nativeSignOuts = 0
            appState.installSignOutRuntime { nativeSignOuts++ }

            val failure =
                saveWhileWriting(controller) {
                    delivery.nativePushSyncMutex.withLock {
                        val signOut = async(Dispatchers.Main) { appState.signOutActiveAccount() }
                        while (!delivery.notificationDeliveryModeMutex.isLocked) delay(1)
                        signOut.cancelAndJoin()
                    }
                }

            assertNull(failure)
            assertEquals(0, nativeSignOuts)
            assertEquals(0, provider.updatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        }

    /** A Sign out that fails releases its hold, so the account that is still signed in can save again. */
    @Test
    fun aFailedSignOutAllowsSavingAgain() =
        runMainLooperTest {
            val controller = controllerWithOwnImage()
            val appState = controller.appState
            var heldDuringSignOut = false
            appState.installSignOutRuntime {
                heldDuringSignOut = AttachmentSaveSettlement.isSettling(ACCOUNT_REF)
                error("native sign-out failed")
            }

            val completion = withContext(Dispatchers.Main) { appState.signOutActiveAccount() }
            val failure = saveWhileWriting(controller) {}

            assertEquals(SignOutCompletion.AccountCleanupIncomplete, completion)
            assertTrue("no Save may start during Sign out", heldDuringSignOut)
            assertNull(failure)
            assertEquals(0, provider.updatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        }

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

    /** An in-flight document materialization aborts when retention fences its ciphertext hash. */
    @Test
    fun documentMaterializationAbortsWhenFencedByCiphertextSha256() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val ciphertextHash = "fe".repeat(32)
            val docRef = reference("fenced.pdf").copy(ciphertextSha256 = ciphertextHash, mediaType = "application/pdf")
            val sharedDir = File(context.cacheDir, MediaCacheDirs.SHARED)
            val before = sharedDir.listFiles().orEmpty().mapTo(HashSet()) { it.name }
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val work =
                async(Dispatchers.Default) {
                    runCatching {
                        materializeDocumentAttachmentSource(context, ACCOUNT_REF, "msg-fenced-doc", 0, docRef) {
                            started.complete(Unit)
                            release.await()
                            AttachmentPlaintext.Bytes("fenced doc bytes".encodeToByteArray())
                        }
                    }
                }
            started.await()
            AttachmentCachePublication.fenceMessagePublications(emptyList(), listOf(ciphertextHash))
            release.complete(Unit)

            val outcome = work.await()
            assertTrue(outcome.exceptionOrNull() is IOException)
            assertTrue(sharedDir.listFiles().orEmpty().none { it.name !in before })
        }

    /** External document open must keep forwarding ciphertextSha256 into capturePermit for retention fencing. */
    @Test
    fun documentMaterializationPassesCiphertextSha256ToCapturePermit() {
        val source = appModuleSource("$MAIN_ROOT/ui/conversation/media/AttachmentDocumentMaterialization.kt")
        assertTrue(
            "AttachmentDocumentMaterialization.kt must pass reference.ciphertextSha256 to capturePermit",
            "AttachmentCachePublication.capturePermit(attachmentKey, reference.ciphertextSha256)" in source,
        )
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

    /** Checks that the last of [copies] stopped after its first chunk and that each left no entry behind. */
    private fun assertStoppedAfterOneChunk(copies: Int = 1) {
        assertEquals("no later chunk is written", DEFAULT_BUFFER_SIZE.toLong(), outputFile.length())
        assertNull("the entry must never be published", provider.updatedValues)
        assertEquals("the partial entry is deleted", copies, provider.deleteCount)
    }

    /** Opens a chat whose own message holds [count] images of [payload] that need no download. */
    private fun controllerWithOwnImage(
        count: Int = 1,
        payload: ByteArray = PAYLOAD,
        appState: WhiteNoiseAppState = emptyAppState(),
        accountRef: String? = null,
    ): ConversationController {
        val controller =
            ConversationController(appState = appState, initialGroup = group(GROUP_A), accountRefOverride = accountRef)
        references = (0 until count).map { reference("photo-$it.png") }
        controller.retainedMediaUploads.put(
            "msg:$MESSAGE_ID",
            RetainedMediaUpload(
                references.map { PendingAttachment(payload, "image/png", it.fileName) },
                caption = null,
            ),
        )
        return controller
    }

    private fun reference(fileName: String) =
        attachmentReference(
            locators = listOf(MediaLocatorFfi("blossom-v1", "https://media.example/$fileName")),
            ciphertextSha256 = "a".repeat(64),
            plaintextSha256 = "b".repeat(64),
            nonceHex = "c".repeat(24),
            fileName = fileName,
            mediaType = "image/png",
        )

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
        const val SAVE_LAUNCHER = "$MAIN_ROOT/ui/conversation/media/AttachmentSaveLaunch.kt"
        const val EXPECTED_OWNER_CHECKED_DECLARATIONS = 7
        const val EMPTY_OWNER_CHECK = "beforePublish = {}"
        val SETTLED_SAVES = listOf("trackAttachmentSave(", "launchAttachmentSave(")

        /** Explicit Saves started from a screen that can close before they finish. */
        val SCREEN_SAVES =
            listOf(
                "ui/medialibrary/MediaLibraryFileSave.kt",
                "ui/conversation/media/MediaViewerSave.kt",
                "ui/conversation/media/TextAttachmentNativeActions.kt",
            )
        val SCREEN_SCOPES = listOf("rememberCoroutineScope", "CoroutineScope")
        val LAUNCHER_STEPS =
            listOf(
                "in RunningAttachmentSaves.keys) return",
                "attachmentExportOwnerCheck()",
                "appState.launchMutation {",
                "trackAttachmentSave(",
                "account = conversationAccountRef",
                "attachments = setOf(savedAttachmentKey(",
            )
        const val SETTLE_HOLD_MS = 200L
        const val WIPE_HOLD = "holdAttachmentSaves(wipedRef) { finishRevokedAccountWipe("
        const val SIGN_OUT_ADMISSION = "accountSession.retireSelectionsForSignOut()"
        const val SIGN_OUT_HOLD = "return holdAttachmentSavesForSignOut(account) {"
        const val MESSAGE_ID = "msg-own-image"
        const val OTHER_ACCOUNT_REF = "bob"
        val OTHER_ACCOUNT_HEX = "b0".repeat(32)
        val PAYLOAD = "own image bytes".toByteArray()
        val LARGE_PAYLOAD = ByteArray(3 * DEFAULT_BUFFER_SIZE) { it.toByte() }

        val EXPORT_ENTRY_POINTS =
            listOf(
                "saveDocumentToDownloads",
                "saveDocumentWithFallback",
                "saveAttachmentToMediaStore",
                "saveImageToGallery",
                "saveVideoToGallery",
            )

        val EXPORT_CALL = Regex("""(?<!fun )\b(${EXPORT_ENTRY_POINTS.joinToString("|")})\(""")

        /** The publisher itself, which threads each caller's check through to the finalize boundary. */
        val EXPORT_PLUMBING =
            setOf("ui/conversation/media/MediaStoreSave.kt", "ui/conversation/media/AttachmentPlatformLaunchers.kt")

        val OWNER_CHECKS =
            mapOf(
                "ui/conversation/media/MessageAttachmentSave.kt" to "controller.attachmentExportOwnerCheck()",
                "ui/medialibrary/MediaLibraryFileSave.kt" to "beforePublish = beforePublish",
                "ui/conversation/media/TextAttachmentNativeActions.kt" to "beforePublish = beforePublish",
                "ui/conversation/media/MediaViewerSave.kt" to "beforePublish)",
                "ui/conversation/share/ReceivedContactActions.kt" to "beforePublish = beforePublish",
            )

        /** Public profile pictures and QR cards the user is viewing, with no attachment source or account owner. */
        val PROFILE_IMAGE_CALLERS = setOf("ui/profile/AvatarViewerSave.kt", "ui/profile/ProfileQrGallerySave.kt")
    }
}
