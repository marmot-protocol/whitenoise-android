package dev.ipf.whitenoise.android.ui.conversation.media

import android.app.Application
import android.os.Looper
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.EphemeralPlaybackSlot
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.PendingAttachment
import dev.ipf.whitenoise.android.state.RetainedMediaUpload
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Verifies owned ephemeral voice playback copies detach and delete on playback-failure invalidation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MediaVoiceCacheTest {
    /** Clearing a failed owned voice attachment detaches its committed entry and deletes its backing file. */
    @Test
    fun clearingOwnedVoiceAttachmentAfterPlaybackFailureDetachesAndDeletesEntry() {
        val context = RuntimeEnvironment.getApplication()
        val account = "acct-voice-${UUID.randomUUID()}"
        val group = StateRecords.groupRecord(groupIdHex = "aa".repeat(32), nostrGroupIdHex = "bb".repeat(32))
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { account },
                accounts = emptyList(),
                activeAccountRef = account,
            )
        val controller = ConversationController(state, group, accountRefOverride = account)
        val messageId = "msg-voice-fail"
        val reference = testVoiceReference()
        controller.retainedMediaUploads.put(
            "msg:$messageId",
            RetainedMediaUpload(
                attachments = listOf(PendingAttachment(byteArrayOf(1, 2, 3, 4), "audio/ogg", "voice.ogg")),
                caption = null,
            ),
        )

        runWithMainLooper {
            val materialized =
                materializeVoiceAttachment(
                    context = context,
                    controller = controller,
                    messageIdHex = messageId,
                    attachmentIndex = 0,
                    reference = reference,
                    mine = true,
                    allowWhileBackgrounded = true,
                )
            val slot =
                EphemeralPlaybackSlot(
                    context.cacheDir,
                    MediaCacheDirs.VOICE,
                    messageId,
                    0,
                    reference.sourceEpoch,
                    reference.ciphertextSha256,
                )
            assertTrue(materialized.exists())
            assertNotNull(EphemeralPlaybackStore.lookupOwned(slot, account, group.groupIdHex))

            clearVoiceAttachmentCacheAfterPlaybackFailure(context, controller, messageId, 0, reference)

            assertNull(EphemeralPlaybackStore.lookupOwned(slot, account, group.groupIdHex))
            assertFalse(materialized.exists())
        }
    }

    private fun testVoiceReference(): MediaAttachmentReferenceFfi =
        MediaAttachmentReferenceFfi(
            locators = emptyList(),
            ciphertextSha256 = "1".repeat(64),
            plaintextSha256 = "2".repeat(64),
            nonceHex = "3".repeat(24),
            fileName = "voice.ogg",
            mediaType = "audio/ogg",
            version = EncryptedMediaVersionFfi.V1,
            sourceEpoch = 1uL,
            dim = null,
            thumbhash = null,
        )

    /** Pumps the Robolectric Main looper while running IO/Main-hopping invalidation work off-main. */
    private fun runWithMainLooper(block: suspend () -> Unit) {
        val completed = AtomicBoolean(false)
        val failure = AtomicReference<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            scope.launch {
                runCatching { block() }.onFailure(failure::set)
                completed.set(true)
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!completed.get() && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue("voice cache test did not complete", completed.get())
        } finally {
            scope.cancel()
        }
        failure.get()?.let { throw it }
    }
}
