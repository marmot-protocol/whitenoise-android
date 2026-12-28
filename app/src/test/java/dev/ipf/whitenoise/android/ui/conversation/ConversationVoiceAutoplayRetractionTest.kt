package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.whitenoise.android.audio.RawVoicePlaybackPlayer
import dev.ipf.whitenoise.android.audio.VoicePlaybackController
import dev.ipf.whitenoise.android.audio.VoicePlaybackPlayer
import dev.ipf.whitenoise.android.media.EphemeralPlaybackStore
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.request
import dev.ipf.whitenoise.android.state.MessageHidePreferences
import dev.ipf.whitenoise.android.state.TimelineMessage
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.timelineAppMessage
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.lang.reflect.Field
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Autoplay must not start a voice note that the reader hid or deleted while its audio was still loading. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ConversationVoiceAutoplayRetractionTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture
    private lateinit var controller: ConversationController
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val preparedPlayers = AtomicInteger()

    /** Opens a chat whose next row is a retained voice note and counts the players autoplay asks for. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        fixture.verifyM4aVoice()
        fixture.retainNatively(0, ByteArray(64) { it.toByte() })
        controller = fixture.groupController()
        controller.timeline = listOf(localTimelineMessage(timelineAppMessage(COMPLETED_ID)), voiceRow())
        VoicePlaybackController.attach(fixture.state.appContext)
        setPlayerFactory { _, _ ->
            preparedPlayers.incrementAndGet()
            throw IOException("Playback is not part of this test")
        }
    }

    /** Restores the shared playback controller and drops the fixture's caches. */
    @After
    fun tearDown() {
        scope.cancel()
        VoicePlaybackController.stop()
        setPlayerFactory(RawVoicePlaybackPlayer.Factory)
        // A copy kept from this test would let the next one skip the load it needs to interrupt.
        EphemeralPlaybackStore.forgetUnder(fixture.state.appContext.cacheDir)
        fixture.close()
    }

    /** Control: an untouched next voice note reaches the player. */
    @Test
    fun theNextVoiceNotePlaysWhenItStaysVisible() {
        completeWhileLoading {}
        assertEquals(1, preparedPlayers.get())
    }

    /** A row that leaves the loaded window without being hidden or deleted still plays. */
    @Test
    fun theNextVoiceNotePlaysWhenItsRowOnlyLeavesTheWindow() {
        completeWhileLoading { controller.timeline = controller.timeline.take(1) }
        assertEquals(1, preparedPlayers.get())
    }

    /** A pending batch hide that starts during the load stops the clip. */
    @Test
    fun aVoiceNoteHiddenWhileLoadingDoesNotPlay() {
        completeWhileLoading {
            controller.batchDeletePresentation.pendingLocalHideIds.value = setOf(request(0).messageIdHex)
        }
        assertEquals(0, preparedPlayers.get())
    }

    /** A hide that already published during the load stops the clip too. */
    @Test
    fun aVoiceNoteWhoseHidePublishedWhileLoadingDoesNotPlay() {
        val hideKey =
            checkNotNull(
                MessageHidePreferences.preferenceKey(controller.conversationAccountRef, controller.group.groupIdHex),
            )
        completeWhileLoading {
            fixture.state.hiddenMessageIdsByAccountGroup
                .getOrPut(hideKey) { mutableStateOf(emptySet()) }
                .value = setOf(request(0).messageIdHex)
            controller.timeline = controller.timeline.take(1)
        }
        assertEquals(0, preparedPlayers.get())
    }

    /** Deleting the note for everyone during the load stops it, even before its row leaves the timeline. */
    @Test
    fun aVoiceNoteDeletedWhileLoadingDoesNotPlay() {
        controller.retainTimelineItemForTest(voiceRow())
        completeWhileLoading {
            controller.batchDeletePresentation.pendingIds.value = setOf(request(0).messageIdHex)
        }
        assertEquals(0, preparedPlayers.get())
    }

    /** The deletion still counts after paging has taken the note's row out of the loaded window. */
    @Test
    fun aVoiceNoteDeletedAfterItsRowLeftTheWindowDoesNotPlay() {
        completeWhileLoading {
            controller.timeline = controller.timeline.take(1)
            controller.batchDeletePresentation.pendingIds.value = setOf(request(0).messageIdHex)
        }
        assertEquals(0, preparedPlayers.get())
    }

    /** A disappearing note whose time runs out during the load stops the clip. */
    @Test
    fun aVoiceNoteThatExpiresWhileLoadingDoesNotPlay() {
        val id = request(0).messageIdHex
        // The deadline has passed, but a received note counts it only once its read is recorded.
        controller.retainTimelineItemForTest(voiceRow(expiresAt = 3uL))
        assertFalse("the note must still be visible when its load starts", controller.isRetainedRowGone(id))
        completeWhileLoading { controller.readAnchoredAtSeconds[id] = 3uL }
        assertEquals(0, preparedPlayers.get())
    }

    /** Finishes the previous note, runs [change] during the next note's load and waits for the chain to end. */
    private fun completeWhileLoading(change: () -> Unit) {
        val changed = AtomicBoolean()
        val chain = scope.coroutineContext.job
        fixture.onLocalAssetProbe = { if (changed.compareAndSet(false, true)) change() }
        composeRule.setContent {
            ConversationVoiceAutoplayChainEffect(
                controller,
                MediaDownloadIntegrationFixture.GROUP,
                fixture.state,
                ZeroFetchGuardFixtures.testTitleCopy(),
                scope,
            )
        }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { completionCallback()("$COMPLETED_ID#0") }
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            changed.get() && chain.children.none()
        }
    }

    /** Builds the received voice note that follows the completed row, optionally a disappearing one. */
    private fun voiceRow(expiresAt: ULong? = null): TimelineMessage {
        val id = request(0).messageIdHex
        val voice = reference(0).copy(fileName = "clip.m4a", mediaType = "audio/mp4")
        val projected =
            timelineRecord(id, 2uL).copy(
                sourceMessageIdHex = qualifiedRequest(0).sourceMessageIdHex,
                media = listOf(MediaAttachmentOutcomeFfi.Accepted(0u, voice)),
            )
        val record = timelineAppMessage(id, 2uL).copy(retentionExpiresAt = expiresAt)
        return localTimelineMessage(record).copy(projected = projected)
    }

    /** Reads the completion callback that the composed chain registered. */
    @Suppress("UNCHECKED_CAST")
    private fun completionCallback(): (String) -> Unit {
        val registration = checkNotNull(controllerField("completionCallback").get(VoicePlaybackController))
        val callback = registration.javaClass.getDeclaredField("callback").apply { isAccessible = true }
        return callback.get(registration) as (String) -> Unit
    }

    /** Swaps the shared controller's player factory. */
    private fun setPlayerFactory(factory: VoicePlaybackPlayer.Factory) {
        controllerField("playerFactory").set(VoicePlaybackController, factory)
    }

    /** Opens a private field of the shared playback controller. */
    private fun controllerField(name: String): Field {
        val field = VoicePlaybackController::class.java.getDeclaredField(name)
        return field.apply { isAccessible = true }
    }

    private companion object {
        const val WAIT_MS = 10_000L
        val COMPLETED_ID = "c".repeat(64)
    }
}
