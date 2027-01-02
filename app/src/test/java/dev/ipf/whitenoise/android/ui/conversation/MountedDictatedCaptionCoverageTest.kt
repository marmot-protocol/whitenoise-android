package dev.ipf.whitenoise.android.ui.conversation

import android.hardware.biometrics.BiometricManager
import android.net.Uri
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.state.AppLockDelay
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.StagedAttachmentSender
import dev.ipf.whitenoise.android.state.collectionLifecycleController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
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
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** A staged caption has distinct editable and outgoing words, including after a failed upload (#6632). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MountedDictatedCaptionCoverageTest {
    /** An unmodified caption belongs to the failed row until Retry succeeds. */
    @Test
    fun photoRestoresWordsUntilRetrySucceeds() = checkCaption()

    /** The outgoing translation must never replace the original draft. */
    @Test
    fun translatedPhotoRetriesTranslationButRestoresOriginal() = checkCaption(translation = "traduit")

    /** A document follows the same recovery rules as a photo. */
    @Test
    fun documentKeepsItsBytesAndOutgoingCaption() = checkCaption(document = true, translation = "traduit")

    /** Typing while upload is pending wins over restoration. */
    @Test
    fun newerTypingWinsBeforeFailure() = checkCaption(beforeFailure = "next")

    /** An edit to the returned words belongs to a new draft. */
    @Test
    fun retryLeavesEditsToRestoredWordsAlone() = checkCaption(afterFailure = "edited")

    /** Do not hydrate the composer under the lock screen. */
    @Test
    fun lockDefersRestorationUntilUnlock() = checkCaption(lock = true)

    /** An expired background session has no visible lock screen until the app returns. */
    @Test
    fun expiredGraceDefersWordsUntilAuthenticated() {
        val release = CompletableDeferred<Unit>()
        earlyPhotoConversation(beforeUpload = {
            release.await()
            error("upload refused")
        }) { fixture ->
            val controller = fixture.controller
            controller.stagedAttachmentSender = fixture.documentSender()
            fixture.state.attachConversationController(controller)
            assertTrue(fixture.state.sendDictationTranscriptIfOriginUnchanged(fixture.dictation()))
            enableLock(fixture)
            val lock = fixture.state.appLock
            lock.updateDelay(AppLockDelay.OneMinute)
            lock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
            fixture.state.setAppInForeground(false)
            lock.activeProbeJob.get()?.join()
            assertTrue(lock.notificationActionsAllowed)
            ShadowSystemClock.advanceBy(Duration.ofMinutes(2))
            assertTrue(!lock.notificationActionsAllowed && !lock.screenVisible && !lock.evaluationPending)
            release.complete(Unit)
            awaitUntil("failed while backgrounded") {
                controller.optimisticMessages.values
                    .singleOrNull()
                    ?.status == MessageStatus.Failed
            }
            assertEquals("", fixture.draftText)
            fixture.state.setAppInForeground(true)
            awaitUntil("expired grace prompts") { lock.screenVisible }
            assertEquals("", fixture.draftText)
            lock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
            awaitUntil("restoration after authentication") { fixture.draftText == "spoken" }
        }
    }

    /** Start a foreground session before enabling the credential prompt. */
    private fun TestScope.enableLock(fixture: EarlyPhotoFixture) {
        fixture.state.setAppInForeground(true)
        val manager = fixture.state.appContext.getSystemService(BiometricManager::class.java)
        Shadow
            .extract<ShadowBiometricManager>(manager)
            .setCanAuthenticate(true)
        fixture.state.appLock.updateRequired(true)
        awaitUntil("app lock") { fixture.state.appLock.screenVisible }
    }

    /** Clearing a new edit while preparation is suspended supersedes the original empty reservation. */
    @Test
    fun clearedDuringPreparationStaysEmpty() = checkCaption(duringPreparation = true)

    /** The original account owns its recovery even while another account is on screen. */
    @Test
    fun switchDuringUploadRestoresOnlyTheOrigin() = checkCaption(translation = "traduit", switch = true)

    /** Unlocking in another account cannot drop the original words or display them there. */
    @Test
    fun switchWhileLockedKeepsRecovery() = checkCaption(lock = true, switch = true)

    /** Drive the mounted route, fail its first upload, and retry the same visible row. */
    private fun checkCaption(
        duringPreparation: Boolean = false,
        switch: Boolean = false,
        lock: Boolean = false,
        document: Boolean = false,
        translation: String? = null,
        beforeFailure: String? = null,
        afterFailure: String? = null,
    ) {
        val release = CompletableDeferred<Unit>()
        var uploads = 0
        var prepare: () -> Unit = {}
        earlyPhotoConversation(beforeSeed = { prepare() }, beforeUpload = {
            release.await()
            check(++uploads > 1) { "first upload refused" }
        }) { fixture ->
            val controller = fixture.controller
            val drops = ComposerImageDropImport(backgroundScope, { "" }, { uri, _ -> uri }, {})
            val sender =
                if (document) fixture.documentSender() else fixture.preparedComposer(this, 1).registeredSender(drops)
            controller.stagedAttachmentSender = sender
            fixture.state.attachConversationController(controller)
            if (duringPreparation) {
                prepare = {
                    fixture.state.setDraft(fixture.account, fixture.group, TextFieldValue("new"))
                    fixture.state.setDraft(fixture.account, fixture.group, TextFieldValue(""))
                }
            }
            val request = fixture.dictation()
            val outgoing = translation?.let(request::translated) ?: request
            assertTrue(fixture.state.sendDictationTranscriptIfOriginUnchanged(outgoing))
            assertEquals(1, fixture.events.count { it == "pending" })
            beforeFailure?.let { fixture.state.setDraft(fixture.account, fixture.group, TextFieldValue(it)) }
            failPendingUpload(fixture, release, lock, switch)
            val failed = controller.optimisticMessages.values.single()
            val retained = requireNotNull(controller.retainedMediaUploads.get(failed.id))
            assertEquals(translation ?: "spoken", retained.caption)
            val attachment = retained.attachments.single()
            if (document) {
                assertArrayEquals(BODY, attachment.plaintextBytes)
            } else {
                assertTrue(attachment.mediaType.startsWith("image/"))
            }
            assertEquals(if (duringPreparation) "" else beforeFailure ?: "spoken", fixture.draftText)
            afterFailure?.let { fixture.state.setDraft(fixture.account, fixture.group, TextFieldValue(it)) }
            if (switch) fixture.retryAfterReopen() else controller.retryFailedSend(failed)
            awaitUntil("durable retry") { fixture.hasPublished && failed.id !in controller.durableAcceptanceCallbacks }
            val published = fixture.events.filter { it.startsWith("publish ") }
            assertEquals(listOf("publish ${translation ?: "spoken"}"), published)
            assertEquals(afterFailure ?: beforeFailure.orEmpty(), fixture.draftText)
        }
    }

    /** Place the switch on either side of failure while the lock controls when recovery may run. */
    private fun TestScope.failPendingUpload(
        fixture: EarlyPhotoFixture,
        release: CompletableDeferred<Unit>,
        lock: Boolean,
        switch: Boolean,
    ) {
        if (lock) enableLock(fixture)
        if (switch && !lock) fixture.state.switchMediaSessionForTest("other")
        release.complete(Unit)
        awaitUntil("failed upload") {
            fixture.controller.optimisticMessages.values
                .singleOrNull()
                ?.status == MessageStatus.Failed
        }
        if (lock) {
            if (switch) fixture.state.switchMediaSessionForTest("other")
            assertEquals("", fixture.draftText)
            fixture.state.appLock.markUnlockSucceeded(dismissRetainedVisibleConversation = false)
            awaitUntil("unlock restoration") { fixture.draftText == "spoken" }
        }
        if (switch) {
            val otherDraft = fixture.state.draftStore.get("other", fixture.group)
            assertEquals("", otherDraft.orEmpty())
            fixture.state.switchMediaSessionForTest(fixture.account)
        }
    }

    /** A switch retires the old media session. Retry from the newly opened chat as the UI does. */
    private suspend fun EarlyPhotoFixture.retryAfterReopen() {
        val reopened = collectionLifecycleController(state, publish = { events += "publish $it" })
        try {
            reopened.retryMembers()
            reopened.retryFailedSend(reopened.optimisticMessages.values.single())
        } finally {
            reopened.onCleared()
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
