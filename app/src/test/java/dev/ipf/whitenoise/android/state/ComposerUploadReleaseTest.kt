package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.MediaUploadResultFfi
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.ACCOUNT_REF
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.CONFIRMED_MESSAGE_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.fileBackedController
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.mediaReference
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.oneAttachmentUpload
import dev.ipf.whitenoise.android.state.ConversationMediaSendFixtures.stagedVideo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/**
 * A composer send gives MDK back the staging of an upload it will never admit, and only that. MDK keeps each uploaded
 * reference staged for seven days until a message admits it, and an account holding 256 of them can upload no more
 * media until they expire (#4900).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
@OptIn(ExperimentalCoroutinesApi::class)
class ComposerUploadReleaseTest {
    /** Every abandon MDK received, as (account, group, ciphertext hashes). */
    private val abandoned = mutableListOf<Triple<String, String, List<String>>>()

    /** A send whose publish failed after its upload keeps the upload for Retry and gives it back once discarded. */
    @Test
    fun discardingAFailedSendGivesItsUploadBack() =
        composerSend(publish = { error("the relay refused the publish") }) { state, controller ->
            controller.sendAttachments(listOf(stagedVideo(state)), null)
            val failed = controller.timeline.single()
            assertEquals(MessageStatus.Failed, failed.status)
            assertTrue("a failed send keeps its upload for Retry", abandoned.isEmpty())
            controller.discardFailedSend(failed)
            assertEquals(listOf(Triple(ACCOUNT_REF, GROUP_ID, listOf(mediaReference().ciphertextSha256))), abandoned)
        }

    /** A Cancel that lands while the upload finishes stops the send before admission and gives the upload back. */
    @Test
    fun cancellingASendWhoseUploadReturnsGivesTheUploadBack() {
        val uploadRunning = CompletableDeferred<Unit>()
        val finishUpload = CompletableDeferred<Unit>()
        var published = false
        composerSend(
            publish = { published = true },
            upload = {
                uploadRunning.complete(Unit)
                finishUpload.await()
                oneAttachmentUpload()
            },
        ) { state, controller ->
            val send = launch { controller.sendAttachments(listOf(stagedVideo(state)), null) }
            uploadRunning.await()
            assertTrue(controller.deleteMessageResult(controller.timeline.single().record, false).isSuccess)
            finishUpload.complete(Unit)
            send.join()
            assertFalse(published)
            assertTrue(controller.timeline.isEmpty())
            assertEquals(listOf(Triple(ACCOUNT_REF, GROUP_ID, listOf(mediaReference().ciphertextSha256))), abandoned)
        }
    }

    /**
     * The release a retained send keeps outlives the conversation screen, so it holds no controller and with it no
     * loaded timeline; one per failed send would otherwise pile up across visits to the chat.
     */
    @Test
    fun aRetainedReleaseHoldsNoConversationController() =
        composerSend { _, controller ->
            val release = controller.uploadedMediaRelease(ACCOUNT_REF)
            val captured = release.javaClass.declaredFields.map { it.type }
            val holdsController = captured.any(ConversationController::class.java::isAssignableFrom)
            assertFalse("the release captures $captured", holdsController)
            release(listOf(mediaReference()))
            assertEquals(listOf(Triple(ACCOUNT_REF, GROUP_ID, listOf(mediaReference().ciphertextSha256))), abandoned)
        }

    /** A sent message owns its upload, so nothing is given back, during the send or when the chat closes. */
    @Test
    fun aSentMessageKeepsItsUpload() =
        composerSend { state, controller ->
            controller.sendAttachments(listOf(stagedVideo(state)), null)
            assertEquals(CONFIRMED_MESSAGE_ID, controller.soleTimelineMessageId)
            controller.clearRetainedUploads()
            assertTrue(abandoned.isEmpty())
        }

    /**
     * Sign-out marks the account signed out before it clears the account's failed sends, and MDK keeps a signed-out
     * account's staging for a later sign-in, so an upload of an account that is not signed in still reaches MDK.
     */
    @Test
    fun anAccountNotSignedInStillGivesItsUploadsBack() =
        composerSend { state, _ ->
            state.abandonUploadedMedia(SIGNED_OUT, GROUP_ID, listOf(mediaReference()))
            assertEquals(listOf(Triple(SIGNED_OUT, GROUP_ID, listOf(mediaReference().ciphertextSha256))), abandoned)
        }

    /**
     * Runs [block] against a file-backed composer send whose transfer returns [upload] and whose publish runs
     * [publish], with native and main work inline so every abandon is recorded by the time the call returns.
     */
    private fun composerSend(
        publish: () -> Unit = {},
        upload: suspend () -> MediaUploadResultFfi = { oneAttachmentUpload() },
        block: suspend TestScope.(WhiteNoiseAppState, ConversationController) -> Unit,
    ) = runTest {
        val inline = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(inline)
        val state = scriptedMediaSendAppState(inline, abandonRecorder())
        val controller = fileBackedController(state, publish = publish) { _, _ -> upload() }
        try {
            controller.retryMembers()
            block(state, controller)
        } finally {
            finishMediaFixture(controller, state)
            Dispatchers.resetMain()
        }
    }

    /** A native boundary that records each abandon and fails every other call, as an uninitialized runtime does. */
    private fun abandonRecorder(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "toString" -> "abandon-recorder"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "abandonUploadedMedia" -> {
                    @Suppress("UNCHECKED_CAST")
                    val references = args!![2] as List<MediaAttachmentReferenceFfi>
                    abandoned += Triple(args[0] as String, args[1] as String, references.map { it.ciphertextSha256 })
                    Unit
                }
                else -> throw IllegalArgumentException("Marmot is not initialized")
            }
        } as MarmotInterface

    private companion object {
        /** An account the app state does not list as signed in. */
        const val SIGNED_OUT = "signed-out-account"
    }
}
