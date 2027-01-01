package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.AttachmentSaveSettlement
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.RetainedMediaUpload
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.holdAttachmentSaves
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.attachmentReference
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.conversation.share.ReceivedContactActions
import dev.ipf.whitenoise.android.ui.conversation.share.SharedContact
import dev.ipf.whitenoise.android.ui.profile.AvatarFullScreenViewer
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_HEX
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.GROUP_A
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.group
import dev.ipf.whitenoise.android.ui.waitUntilIdleLooper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A Save tapped in the document viewer, the text reader, a contact card or the picture viewer belongs to the app: it
 * publishes one file and shows one message after that surface closes, and only retiring the account stops it. The
 * write is held part-way meanwhile.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ViewerSaveAfterCloseCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val barrier = MediaStoreWriteBarrier()
    private val writing = AtomicBoolean()
    private lateinit var outputFile: File
    private lateinit var provider: RecordingMediaProvider
    private lateinit var appState: WhiteNoiseAppState
    private lateinit var controller: ConversationController
    private var shown by mutableStateOf(true)

    /** Prepares an app whose public folder holds every write until the test releases it. */
    @Before
    fun setUp() {
        outputFile = File.createTempFile("viewer-save", ".bin")
        provider = RecordingMediaProvider(outputFile, context.contentResolver)
        provider.onWrite = {
            writing.set(true)
            barrier.hold()
        }
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        appState = emptyAppState()
        controller = ConversationController(appState = appState, initialGroup = group(GROUP_A))
    }

    /** Releases a write a failed test left held and removes the private file. */
    @After
    fun tearDown() {
        barrier.release()
        controller.onCleared()
        ShadowContentResolver.reset()
        outputFile.delete()
    }

    /** Closing the document viewer mid-save still saves the document. */
    @Test fun aDocumentSaveFinishesAfterItsViewerCloses() {
        showDocumentViewer()
        tapMenuSave(R.string.more_options, R.string.save)
        closeDuringTheWrite()

        barrier.release()

        assertOneSavedFileAndAppMessage(R.string.shared_media_saved, PAYLOAD)
    }

    /** Closing the text reader mid-save still saves the file, and a second Save meanwhile adds no copy. */
    @Test fun aTextFileSaveFinishesAfterItsReaderCloses() {
        showTextReader()
        tapMenuSave(R.string.more_options, R.string.save)
        closeDuringTheWrite()
        composeRule.runOnIdle { shown = true }
        tapMenuSave(R.string.more_options, R.string.save)
        closeDuringTheWrite()

        barrier.release()

        assertOneSavedFileAndAppMessage(R.string.shared_media_saved, PAYLOAD)
    }

    /** A contact card that leaves the screen mid-save still saves the card, and returns with its actions off. */
    @Test fun aContactCardSaveFinishesAfterItsCardLeaves() {
        showContactCard()
        tapContactSave()
        closeDuringTheWrite()
        composeRule.runOnIdle { shown = true }
        tapContactSave()
        closeDuringTheWrite()

        barrier.release()

        assertOneSavedFileAndAppMessage(R.string.contact_vcf_saved, PAYLOAD)
    }

    /** Closing the picture viewer mid-save still saves the picture. */
    @Test fun aPictureSaveFinishesAfterItsViewerCloses() {
        val picture = showPictureViewer()
        tapMenuSave(R.string.actions, R.string.media_save)
        closeDuringTheWrite()

        barrier.release()

        assertOneSavedFileAndAppMessage(R.string.media_saved, picture)
    }

    /** A picture viewer that is still open shows the result itself, so the app adds no second message. */
    @Test fun anOpenPictureViewerShowsTheOnlyMessage() {
        showPictureViewer()
        tapMenuSave(R.string.actions, R.string.media_save)
        composeRule.waitUntilIdleLooper { writing.get() }

        barrier.release()

        composeRule.waitUntilIdleLooper {
            composeRule.onAllNodesWithText(text(R.string.media_saved)).fetchSemanticsNodes().size == 1
        }
        assertNothingReportedByTheApp()
    }

    /** Sign Out & Wipe settles a closed text reader's save: the partial entry goes and nothing is reported. */
    @Test fun wipingTheAccountStopsAClosedReadersSave() {
        showTextReader()
        tapMenuSave(R.string.more_options, R.string.save)
        closeDuringTheWrite()

        assertWipeDeletesThePartialEntry()
    }

    /** Sign Out & Wipe settles a closed picture viewer's save the same way. */
    @Test fun wipingTheAccountStopsAClosedPictureViewersSave() {
        showPictureViewer()
        tapMenuSave(R.string.actions, R.string.media_save)
        closeDuringTheWrite()

        assertWipeDeletesThePartialEntry()
    }

    /** Every production screen that opens the picture viewer passes the app that owns its Save. */
    @Test fun everyPictureViewerCallerOwnsItsSave() {
        val calls =
            appModuleFile("src/main/java/dev/ipf/whitenoise/android")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { file -> viewerCalls(file.readText()).map { file.name to it } }
                .toList()
        assertEquals(PICTURE_VIEWER_CALLERS, calls.map { it.first }.toSet())
        calls.forEach { (name, call) -> assertTrue("$name must pass appState", PASSES_APP_STATE in call) }
        val details = appModuleFile("src/main/java/dev/ipf/whitenoise/android/$GROUP_DETAILS").readText()
        assertTrue("the group details header must pass appState", DETAILS_HEADER_CALL in details)
    }

    /** The caller check reads a call on one line as well as one over several lines, and skips the declaration. */
    @Test fun theCallerCheckSeesEveryCallLayout() {
        val source =
            """
            internal fun AvatarFullScreenViewer(name: String) = Unit
            AvatarFullScreenViewer(name = title(), onClose = {})
            AvatarFullScreenViewer(
                name = title(),
                appState = appState,
            )
            """.trimIndent()

        assertEquals(listOf(false, true), viewerCalls(source).map { PASSES_APP_STATE in it })
    }

    /** Every picture viewer call in [source], from its name to its own closing parenthesis. */
    private fun viewerCalls(source: String): List<String> =
        VIEWER_CALL
            .findAll(source)
            .map { call ->
                var open = 0
                source.substring(call.range.first).let { rest ->
                    val end =
                        rest.indices.first { at ->
                            if (rest[at] == '(') open++
                            rest[at] == ')' && --open == 0
                        }
                    rest.substring(0, end + 1)
                }
            }.toList()

    /** Opens the production document viewer on an own HTML file. */
    private fun showDocumentViewer() {
        val reference = ownAttachment("page.html", "text/html")
        show {
            DocumentAttachmentViewer(
                kind = DocumentAttachmentKind.Html,
                name = reference.fileName,
                account = ACCOUNT_REF,
                source = MESSAGE_ID,
                actions = readerActions(reference),
                withHtmlBytes = { it(HtmlReaderBytes.of(AttachmentPlaintext.Bytes(PAYLOAD))) },
                retryLoad = { reload -> reload() },
                withPdfFile = {},
                locked = { false },
                onOpenExternal = null,
                onDismiss = { shown = false },
            )
        }
    }

    /** Opens the production text reader on an own text file. */
    private fun showTextReader() {
        val reference = ownAttachment("notes.txt", "text/plain")
        show {
            TextAttachmentReaderDialog(
                actions = readerActions(reference),
                candidate = checkNotNull(textAttachmentCandidate("text/plain", "notes.txt")),
                appState = appState,
                speechContext = null,
                loadBytes = { PAYLOAD },
                retryLoad = { reload -> reload() },
                onOpenExternal = null,
                onDismiss = { shown = false },
            )
        }
    }

    /** Shows the production actions of an own contact card. */
    private fun showContactCard() {
        val reference = ownAttachment("ada.vcf", "text/vcard")
        show {
            ReceivedContactActions(
                contact = SharedContact(name = "Ada", phone = "123", email = null),
                messageIdHex = MESSAGE_ID,
                attachmentIndex = 0,
                reference = reference,
                mine = true,
                controller = controller,
                appState = appState,
            )
        }
    }

    /** Opens the production picture viewer on a stored picture and returns its bytes. */
    private fun showPictureViewer(): ByteArray {
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        val bytes =
            ByteArrayOutputStream().use { output ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                output.toByteArray()
            }
        val picture = bitmap.asImageBitmap()
        show {
            AvatarFullScreenViewer(
                title = "Ada",
                seed = "ada",
                picture = picture,
                onDismiss = { shown = false },
                readLocalBytes = { bytes },
                appState = appState,
            )
        }
        return bytes
    }

    /** The production actions of the document viewer and the text reader. */
    @Composable
    private fun readerActions(reference: MediaAttachmentReferenceFfi): TextAttachmentNativeActions =
        rememberTextAttachmentNativeActions(controller, appState, MESSAGE_ID, 0, reference, mine = true)

    /** Shows [content] until it closes. */
    private fun show(content: @Composable () -> Unit) = composeRule.setThemed { if (shown) content() }

    /** Puts an own message with one [fileName] attachment in the conversation, with its bytes kept on this device. */
    private fun ownAttachment(
        fileName: String,
        mediaType: String,
    ): MediaAttachmentReferenceFfi {
        val reference =
            attachmentReference(
                fileName = fileName,
                mediaType = mediaType,
                ciphertextSha256 = "a".repeat(64),
                plaintextSha256 = "b".repeat(64),
                nonceHex = "c".repeat(24),
            )
        controller.retainedMediaUploads.put(
            "msg:$MESSAGE_ID",
            RetainedMediaUpload(listOf(PendingAttachment(PAYLOAD, mediaType, fileName)), caption = null),
        )
        val record = timelineAppMessage(MESSAGE_ID).copy(sender = ACCOUNT_HEX, direction = "sent")
        val projected =
            timelineRecord(MESSAGE_ID, 1uL).copy(media = listOf(MediaAttachmentOutcomeFfi.Accepted(0u, reference)))
        controller.timeline = listOf(localTimelineMessage(record).copy(projected = projected))
        return reference
    }

    /** Taps [saveRes] in the overflow menu described by [menuRes]. */
    private fun tapMenuSave(
        menuRes: Int,
        saveRes: Int,
    ) {
        composeRule.onNodeWithContentDescription(text(menuRes)).performClick()
        composeRule.onNodeWithText(text(saveRes)).performClick()
    }

    /** Taps the contact card's Save. */
    private fun tapContactSave() {
        composeRule.onNodeWithContentDescription(text(R.string.contact_save_vcf)).performClick()
    }

    /** Waits until the write is held, then removes the surface that started the save. */
    private fun closeDuringTheWrite() {
        composeRule.waitUntilIdleLooper { writing.get() }
        composeRule.runOnIdle { shown = false }
        composeRule.waitForIdle()
    }

    /** Waits for the app's one [titleRes] notice, then checks that exactly one whole file was published. */
    private fun assertOneSavedFileAndAppMessage(
        titleRes: Int,
        bytes: ByteArray,
    ) {
        composeRule.waitUntilIdleLooper { appState.transientNotice != null }
        composeRule.runOnIdle {
            assertEquals(AppText.Resource(titleRes), appState.transientNotice?.title)
            assertEquals("only one notice was ever published", 1L, appState.transientNotice?.id)
            assertNull(appState.toast)
        }
        assertEquals(1, provider.insertCount)
        assertEquals(0, provider.updatedValues?.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
        assertEquals(0, provider.deleteCount)
        assertArrayEquals(bytes, outputFile.readBytes())
    }

    /** Wipes the account during the held write and checks that the save leaves neither a file nor a message. */
    private fun assertWipeDeletesThePartialEntry() {
        var deletedWhenSettled = 0
        val wipe =
            CoroutineScope(Dispatchers.Default).launch {
                holdAttachmentSaves(ACCOUNT_REF) { deletedWhenSettled = provider.deleteCount }
            }
        composeRule.waitUntilIdleLooper { AttachmentSaveSettlement.isSettling(ACCOUNT_REF) }
        barrier.release()
        composeRule.waitUntilIdleLooper { wipe.isCompleted }

        assertEquals("the partial entry is gone before the wipe goes on", 1, deletedWhenSettled)
        assertNull("the entry must never be published", provider.updatedValues)
        assertNothingReportedByTheApp()
    }

    /** Checks that the app itself showed neither a notice nor a failure. */
    private fun assertNothingReportedByTheApp() =
        composeRule.runOnIdle {
            assertNull(appState.transientNotice)
            assertNull(appState.toast)
        }

    /** The English text of [id]. */
    private fun text(id: Int): String = context.getString(id)

    private companion object {
        const val MESSAGE_ID = "own-file"
        const val DETAILS_HEADER_CALL = "GroupDetailsHeader(\n            appState = appState,"
        const val GROUP_DETAILS = "ui/group/GroupDetailsOverview.kt"

        const val PASSES_APP_STATE = "appState = appState"

        /** The start of a call in any layout, but not the declaration. */
        val VIEWER_CALL = Regex("""(?<!fun )\bAvatarFullScreenViewer\(""")
        val PAYLOAD = "own attachment bytes".toByteArray()
        val PICTURE_VIEWER_CALLERS =
            setOf(
                "GroupDetailsHeader.kt",
                "GroupEditScreen.kt",
                "ProfileEditScreen.kt",
                "ProfileSheetFullScreenViewers.kt",
            )
    }
}
