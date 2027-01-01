package dev.ipf.whitenoise.android.ui.conversation

import android.hardware.biometrics.BiometricManager
import android.net.Uri
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.StagedAttachmentSender
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBiometricManager

/** A staged caption has distinct editable and outgoing words, including after a failed upload (#6632). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MountedDictatedCaptionCoverageTest {
    @Test
    fun photoRestoresWordsUntilRetrySucceeds() = checkCaption()

    @Test
    fun translatedPhotoRetriesTranslationButRestoresOriginal() = checkCaption(translation = "traduit")

    @Test
    fun documentKeepsItsBytesAndOutgoingCaption() = checkCaption(document = true, translation = "traduit")

    @Test
    fun newerTypingWinsBeforeFailure() = checkCaption(beforeFailure = "next")

    @Test
    fun retryLeavesEditsToRestoredWordsAlone() = checkCaption(afterFailure = "edited")

    @Test
    fun lockDefersRestorationUntilUnlock() = checkCaption(lock = true)

    private fun checkCaption(
        lock: Boolean = false,
        document: Boolean = false,
        translation: String? = null,
        beforeFailure: String? = null,
        afterFailure: String? = null,
    ) {
        val release = CompletableDeferred<Unit>()
        var uploads = 0
        earlyPhotoConversation(beforeUpload = {
            release.await()
            check(++uploads > 1) { "first upload refused" }
        }) { fixture ->
            val controller = fixture.controller
            val drops = ComposerImageDropImport(backgroundScope, { "" }, { uri, _ -> uri }, {})
            val sender =
                if (document) fixture.documentSender() else fixture.preparedComposer(this, 1).registeredSender(drops)
            controller.stagedAttachmentSender = sender
            fixture.state.attachConversationController(controller)
            val request = fixture.dictation()
            assertTrue(fixture.state.sendDictationTranscriptIfOriginUnchanged(translation?.let(request::translated) ?: request))
            assertEquals(1, fixture.events.count { it == "pending" })
            beforeFailure?.let { fixture.state.setDraft(fixture.account, fixture.group, TextFieldValue(it)) }
            if (lock) {
                Shadow
                    .extract<ShadowBiometricManager>(fixture.state.appContext.getSystemService(BiometricManager::class.java))
                    .setCanAuthenticate(true)
                fixture.state.appLock.updateRequired(true)
                awaitUntil("app lock") { fixture.state.appLock.screenVisible }
            }
            release.complete(Unit)
            awaitUntil("failed upload") {
                controller.optimisticMessages.values
                    .singleOrNull()
                    ?.status == MessageStatus.Failed
            }
            if (lock) {
                assertEquals("", fixture.draftText)
                fixture.state.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
                awaitUntil("unlock restoration") { fixture.draftText == "spoken" }
            }
            val failed = controller.optimisticMessages.values.single()
            val retained = requireNotNull(controller.retainedMediaUploads.get(failed.id))
            assertEquals(translation ?: "spoken", retained.caption)
            val attachment = retained.attachments.single()
            if (document) assertArrayEquals(BODY, attachment.plaintextBytes) else assertTrue(attachment.mediaType.startsWith("image/"))
            assertEquals(beforeFailure ?: "spoken", fixture.draftText)
            afterFailure?.let { fixture.state.setDraft(fixture.account, fixture.group, TextFieldValue(it)) }
            controller.retryFailedSend(failed)
            awaitUntil("durable retry") { fixture.hasPublished && failed.id !in controller.durableAcceptanceCallbacks }
            assertEquals(listOf("publish ${translation ?: "spoken"}"), fixture.events.filter { it.startsWith("publish ") })
            assertEquals(afterFailure ?: beforeFailure.orEmpty(), fixture.draftText)
        }
    }

    /** Supply a prepared file to the same queue as the mounted shelf without opening a provider. */
    private fun EarlyPhotoFixture.documentSender() =
        StagedAttachmentSender({ true }, { false }) { caption, handover, result ->
            val uri = Uri.parse("content://fixture/notes.txt")
            val file = PendingAttachment(BODY, "text/plain", "notes.txt")
            sender.sendStagedAttachments(
                imageSlots = emptyList(),
                documentUris = listOf(uri),
                caption = caption,
                preparedDocumentAttachments = mapOf(uri to file),
                admission = StagedSendAdmission(handover = handover),
                onAccepted = { result(true) },
                onRejected = { result(false) },
            )
        }

    private companion object {
        val BODY = "notes".toByteArray()
    }
}
