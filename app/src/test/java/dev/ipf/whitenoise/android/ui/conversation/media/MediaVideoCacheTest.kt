package dev.ipf.whitenoise.android.ui.conversation.media

import android.app.Application
import android.os.Looper
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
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

/** Verifies owned ephemeral video playback copies detach and delete on playback-failure invalidation. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MediaVideoCacheTest {
    /** Clearing a failed owned video attachment detaches its committed entry and deletes its backing file. */
    @Test
    fun clearingOwnedVideoAttachmentAfterPlaybackFailureDetachesAndDeletesEntry() {
        val context = RuntimeEnvironment.getApplication()
        val account = "acct-video-${UUID.randomUUID()}"
        val group = StateRecords.groupRecord(groupIdHex = "cc".repeat(32), nostrGroupIdHex = "dd".repeat(32))
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { account },
                accounts = emptyList(),
                activeAccountRef = account,
            )
        val controller = ConversationController(state, group, accountRefOverride = account)
        val messageId = "msg-video-fail"
        val reference =
            MediaAttachmentReferenceFfi(
                locators = emptyList(),
                ciphertextSha256 = "4".repeat(64),
                plaintextSha256 = "5".repeat(64),
                nonceHex = "6".repeat(24),
                fileName = "clip.mp4",
                mediaType = "video/mp4",
                version = EncryptedMediaVersionFfi.V1,
                sourceEpoch = 1uL,
                dim = null,
                thumbhash = null,
            )
        controller.retainedMediaUploads.put(
            "msg:$messageId",
            RetainedMediaUpload(
                attachments = listOf(PendingAttachment(byteArrayOf(5, 6, 7, 8), "video/mp4", "clip.mp4")),
                caption = null,
            ),
        )
        EphemeralPlaybackStore.setAppBackgrounded(false, context.cacheDir)

        runWithMainLooper {
            val materialized =
                materializeVideoAttachment(
                    context = context,
                    controller = controller,
                    messageIdHex = messageId,
                    attachmentIndex = 0,
                    reference = reference,
                    mine = true,
                )
            assertTrue(materialized.exists())
            assertNotNull(cachedVideoAttachmentFile(context, messageId, 0, reference, account, group.groupIdHex))

            clearVideoAttachmentCacheAfterPlaybackFailure(context, controller, messageId, 0, reference, mine = true)

            assertNull(cachedVideoAttachmentFile(context, messageId, 0, reference, account, group.groupIdHex))
            assertFalse(materialized.exists())
        }
    }

    /** Blank-account fixtures resolve unowned replacement epochs while real accounts stay isolated. */
    @Test
    fun blankAccountProbeFindsUnownedReplacementWhileOwnedControllerStaysIsolated() {
        val context = RuntimeEnvironment.getApplication()
        val group = StateRecords.groupRecord(groupIdHex = "ee".repeat(32), nostrGroupIdHex = "ff".repeat(32))
        val blankState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = "",
            )
        val blankController = ConversationController(blankState, group)
        val ownedAccount = "acct-isolated-${UUID.randomUUID()}"
        val ownedState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { ownedAccount },
                accounts = emptyList(),
                activeAccountRef = ownedAccount,
            )
        val ownedController = ConversationController(ownedState, group, accountRefOverride = ownedAccount)
        val messageId = "msg-video-replace"
        val epoch2 =
            MediaAttachmentReferenceFfi(
                locators = emptyList(),
                ciphertextSha256 = "7".repeat(64),
                plaintextSha256 = "8".repeat(64),
                nonceHex = "9".repeat(24),
                fileName = "clip.mp4",
                mediaType = "video/mp4",
                version = EncryptedMediaVersionFfi.V1,
                sourceEpoch = 2uL,
                dim = null,
                thumbhash = null,
            )
        EphemeralPlaybackStore.setAppBackgrounded(false, context.cacheDir)

        runWithMainLooper {
            val replacement = materializeVideoAttachment(context, messageId, 0, epoch2) { byteArrayOf(9, 8, 7, 6) }
            assertTrue(replacement.exists())
            val blankProbe = videoCacheProbeForController(blankController)
            val ownedProbe = videoCacheProbeForController(ownedController)
            val customResolver: VideoViewerFileResolver = { _, _, _, _, _, _, _ -> replacement }
            val customResolverProbe =
                videoCacheProbeForController(ownedController, videoFileResolver = customResolver)
            assertTrue(blankProbe(context, messageId, 0, epoch2)?.absolutePath == replacement.absolutePath)
            assertTrue(customResolverProbe(context, messageId, 0, epoch2)?.absolutePath == replacement.absolutePath)
            assertNull(ownedProbe(context, messageId, 0, epoch2))
            EphemeralPlaybackStore.retireIfTracked(replacement)
        }
    }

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
            assertTrue("video cache test did not complete", completed.get())
        } finally {
            scope.cancel()
        }
        failure.get()?.let { throw it }
    }
}
