package dev.ipf.whitenoise.android.state

import android.app.Application
import dev.ipf.whitenoise.android.media.AttachmentBodyFence
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID

/** Verifies own-send reconciliation never leaks retained upload buffers when captured during reconciliation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ConversationUploadedMediaCacheTest {
    /** Reconciling an accepted-pending upload captured during reconciliation clears both upload tracking maps. */
    @Test
    fun handoffClearsAcceptedPendingMapsWhenCapturedDuringReconciliation() {
        val account = "acct-upload-${UUID.randomUUID()}"
        val state =
            WhiteNoiseAppState(
                context = RuntimeEnvironment.getApplication(),
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { account },
                accounts = emptyList(),
                activeAccountRef = account,
            )
        val group = StateRecords.groupRecord(groupIdHex = "ee".repeat(32), nostrGroupIdHex = "ff".repeat(32))
        val controller = ConversationController(state, group, accountRefOverride = account)
        val optimisticKey = "msg:opt-reconcile"

        assertTrue(AttachmentBodyFence.beginReconciliation(account))
        val tokenDuringReconciliation =
            try {
                AttachmentBodyFence.capture(account)
            } finally {
                AttachmentBodyFence.endReconciliation(account)
            }
        assertNull(tokenDuringReconciliation)

        val retained =
            RetainedMediaUpload(
                attachments = listOf(PendingAttachment(byteArrayOf(1, 2, 3, 4), "image/png", "photo.png")),
                caption = null,
            ).apply {
                acceptedPending = true
                bodyPublicationToken = tokenDuringReconciliation
            }
        controller.retainedMediaUploads.put(optimisticKey, retained)
        controller.activeUploadKeys.add(optimisticKey)

        controller.handoffOwnMediaCacheOnReconcile(optimisticKey, projectedMessageIdHex = "confirmed-1")

        assertNull(controller.retainedMediaUploads.get(optimisticKey))
        assertFalse(optimisticKey in controller.activeUploadKeys)
    }
}
