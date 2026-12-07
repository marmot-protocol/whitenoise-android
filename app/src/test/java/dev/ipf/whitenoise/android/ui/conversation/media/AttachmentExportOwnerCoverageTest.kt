package dev.ipf.whitenoise.android.ui.conversation.media

import android.provider.MediaStore
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaLocatorFfi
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
    private companion object {
        const val SETTLE_HOLD_MS = 200L
        const val MESSAGE_ID = "msg-own-image"
        const val OTHER_ACCOUNT_REF = "bob"
        val OTHER_ACCOUNT_HEX = "b0".repeat(32)
        val PAYLOAD = "own image bytes".toByteArray()

    }
}
