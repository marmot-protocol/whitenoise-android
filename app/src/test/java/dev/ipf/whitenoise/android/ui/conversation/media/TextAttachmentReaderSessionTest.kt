package dev.ipf.whitenoise.android.ui.conversation.media

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.speech.tts.TextToSpeech
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.tts.FakeSessionEngine
import dev.ipf.whitenoise.android.audio.tts.TtsPassage
import dev.ipf.whitenoise.android.audio.tts.TtsPlaybackForegroundService
import dev.ipf.whitenoise.android.audio.tts.TtsPlaybackSessionHost
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.audio.tts.prepareSpeech
import dev.ipf.whitenoise.android.audio.tts.speech.SpeechContext
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.TtsSentenceActions
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.NoDrafts
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.runningLocalAccount
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.setThemed
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalReaderPreparationDispatcher
import dev.ipf.whitenoise.android.ui.conversation.messages.TtsReadAloudSentenceHighlightRangeKey
import dev.ipf.whitenoise.android.ui.ttsSentenceAccessibilityActions
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w360dp-h780dp-mdpi")
class TextAttachmentReaderSessionTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val resolver = TtsPlaybackForegroundService.hostResolver
    private val appState = createAppState()
    private val engine = FakeSessionEngine()
    private var visible by mutableStateOf(true)
    private var service: ServiceController<TtsPlaybackForegroundService>? = null

    @After
    fun releaseSession() {
        appState.stopSpeaking()
        service?.destroy()
        TtsPlaybackForegroundService.hostResolver = resolver
    }

    /** Closing and reopening the real reader preserves its queue, cursor and notification controls. */
    @Test
    fun readerStartsOneOwnedSessionAndBackgroundControlsRestoreItsPausedCursor() {
        startReaderSession()
        val session = appState.ttsController.state.value.sessionId
        val passage = requireNotNull(appState.ttsController.state.value.passage)
        appState.ttsController.seekToSentence(passage.messageIdHex, 1, passage.projectionId)
        composeRule.onNodeWithContentDescription(context.getString(R.string.close)).performClick()
        val spoken = engine.spoken.size
        notificationAction(TtsPlaybackForegroundService.ACTION_PAUSE)
        assertTrue(appState.ttsController.state.value is TtsState.Paused)
        composeRule.runOnIdle { visible = true }
        waitForBody()
        composeRule.waitUntil(5_000) {
            composeRule
                .onNodeWithText(source, useUnmergedTree = true)
                .fetchSemanticsNode()
                .config
                .contains(TtsReadAloudSentenceHighlightRangeKey)
        }
        composeRule
            .onNodeWithText(source, useUnmergedTree = true)
            .assert(SemanticsMatcher.keyIsDefined(TtsReadAloudSentenceHighlightRangeKey))
        assertEquals(session, appState.ttsController.state.value.sessionId)
        assertEquals(
            1,
            appState.ttsController.state.value.passage
                ?.sentenceIndex,
        )
        assertEquals(spoken, engine.spoken.size)
        notificationAction(TtsPlaybackForegroundService.ACTION_PLAY)
        assertTrue(appState.ttsController.state.value is TtsState.Speaking)
        assertEquals(session, appState.ttsController.state.value.sessionId)
        notificationAction(TtsPlaybackForegroundService.ACTION_STOP)
        assertTrue(appState.ttsController.state.value is TtsState.Idle)
    }

    /** The production staged host dismisses both readers on owner invalidation and cannot revive the session. */
    @Test fun stagedReaderClosesOnRemovalAndDoesNotReopenWhenUriReturns() {
        val uri = android.net.Uri.parse("content://expired/notes.txt")
        val artifact = ComposerDocumentReaderTest.prepared("text/plain", "notes.txt")
        val selected = ComposerDocumentSelection(uri, artifact)
        var uris by mutableStateOf(listOf(uri))
        var selectedSession by mutableStateOf<ComposerDocumentSelection?>(selected)
        composeRule.setThemed {
            selectedSession?.let { selection ->
                ComposerDocumentReader(
                    selection,
                    appState,
                    "account",
                    sourceIsCurrent = { selection.isCurrent(uris, mapOf(uri to artifact), false) },
                    onDismiss = { selectedSession = null },
                )
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("prepared bytes", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithContentDescription(context.getString(R.string.read_aloud)).assertDoesNotExist()
        composeRule.onNodeWithContentDescription(context.getString(R.string.share)).assertDoesNotExist()
        // The rule does not apply global writes made while the dialog window is open; production's
        // GlobalSnapshotManager does, so the tests publish them explicitly.
        composeRule.runOnIdle {
            uris = emptyList()
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) { selectedSession == null }
        composeRule.runOnIdle { uris = listOf(uri) }
        composeRule.onNodeWithText("prepared bytes").assertDoesNotExist()
        assertTrue(appState.ttsController.state.value is TtsState.Idle)
    }

    @Test fun stagedReaderClosesWhenSendClaimsTheSource() {
        val uri = android.net.Uri.parse("content://expired/notes.txt")
        val artifact = ComposerDocumentReaderTest.prepared("text/plain", "notes.txt")
        val selection = ComposerDocumentSelection(uri, artifact)
        val sendClaim =
            dev.ipf.whitenoise.android.state
                .StagedAttachmentSendClaim()
        var attached by mutableStateOf(true)
        composeRule.setThemed {
            if (attached) {
                ComposerDocumentReader(
                    selection,
                    appState,
                    "account",
                    sourceIsCurrent = {
                        selection.isCurrent(listOf(uri), mapOf(uri to artifact), sendClaim.isHeld)
                    },
                    onDismiss = { attached = false },
                )
            }
        }
        composeRule.waitUntil(5_000) {
            composeRule.onAllNodesWithText("prepared bytes", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.runOnIdle {
            checkNotNull(sendClaim.tryClaim())
            Snapshot.sendApplyNotifications()
        }
        composeRule.waitUntil(5_000) { !attached }
        composeRule.onNodeWithText("prepared bytes").assertDoesNotExist()
    }

    /** Sentence advances within the same document/session keep sentence actions stable and the chooser open. */
    @Test
    fun sentenceChooserStaysOpenAndActionsStayStableAcrossSentenceAdvances() {
        val preview = TextAttachmentPreview(candidate, source)
        val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0)
        val prepared = requireNotNull(entry.prepareSpeech(SpeechContext(Locale.US)))
        val readerState = TextAttachmentReaderState.Ready(preview)
        var ttsState by mutableStateOf<TtsState>(readerSpeakingState(entry, sessionId = 1L, sentenceIndex = 0))
        var latestActions: TtsSentenceActions? = null

        composeRule.setThemed {
            val selection = rememberTextAttachmentSelectionController(candidate, readerState)
            val scroll = rememberScrollState()
            val playback = TextAttachmentPlayback(entry, ttsState, prepared, { true }, { _, _ -> null }, {})
            val ui = rememberTextAttachmentTtsUi(playback, selection, scroll)
            latestActions = ui.sentenceActions
            val a11yActions = ttsSentenceAccessibilityActions("plain", source, ui.sentenceActions)
            Text(source, Modifier.semantics { customActions = a11yActions })
        }
        // The sentence index is built off the main thread first.
        composeRule.waitUntil(5_000) { latestActions !in listOf(null, TtsSentenceActions.Idle) }
        composeRule.waitForIdle()
        val initialActions = requireNotNull(latestActions)
        val customActions =
            composeRule
                .onNodeWithText(source)
                .fetchSemanticsNode()
                .config[SemanticsActions.CustomActions]
        composeRule.runOnIdle { customActions.single().action() }
        composeRule.onNodeWithText("2. Second sentence.").assertIsDisplayed()

        // Advancing to the next sentence or pausing within the same session must preserve actions and chooser state.
        composeRule.runOnIdle { ttsState = readerSpeakingState(entry, sessionId = 1L, sentenceIndex = 1) }
        composeRule.waitForIdle()
        assertSame(initialActions, latestActions)
        composeRule.onNodeWithText("2. Second sentence.").assertIsDisplayed()

        composeRule.runOnIdle { ttsState = readerPausedState(entry, sessionId = 1L, sentenceIndex = 1) }
        composeRule.waitForIdle()
        assertSame(initialActions, latestActions)
        composeRule.onNodeWithText("2. Second sentence.").assertIsDisplayed()

        // Replacing the session invalidates the chooser owner; going Idle clears it completely.
        composeRule.runOnIdle { ttsState = readerSpeakingState(entry, sessionId = 2L, sentenceIndex = 0) }
        composeRule.waitForIdle()
        assertNotSame(TtsSentenceActions.Idle, latestActions)
        assertNotSame(initialActions, latestActions)
        composeRule.onNodeWithText("2. Second sentence.").assertDoesNotExist()

        composeRule.runOnIdle { ttsState = TtsState.Idle() }
        composeRule.waitForIdle()
        assertSame(TtsSentenceActions.Idle, latestActions)
    }

    /** An index that finishes after its document changed, or after playback stopped, offers no sentence (#5955). */
    @Test
    fun lateSentenceIndexIsDiscardedWhenTheDocumentChangesOrPlaybackStops() {
        val pending = ArrayDeque<Runnable>()
        val held =
            object : CoroutineDispatcher() {
                /** Keeps index work until the test runs it. */
                override fun dispatch(
                    context: CoroutineContext,
                    block: Runnable,
                ) {
                    pending += block
                }
            }
        val replacement = "Replacement sentence. Last sentence."
        var text by mutableStateOf(source)
        var speaking by mutableStateOf(true)
        var latestActions: TtsSentenceActions? = null
        composeRule.setThemed {
            CompositionLocalProvider(LocalReaderPreparationDispatcher provides held) {
                val preview = remember(text) { TextAttachmentPreview(candidate, text) }
                val entry = remember(preview) { textAttachmentTtsEntry(preview, "alice", "Alice", "message", 0) }
                val prepared = remember(entry) { entry.prepareSpeech(SpeechContext(Locale.US)) }
                val state = if (speaking) readerSpeakingState(entry, 1L, 0) else TtsState.Idle()
                val selection =
                    rememberTextAttachmentSelectionController(candidate, TextAttachmentReaderState.Ready(preview))
                val playback = TextAttachmentPlayback(entry, state, prepared, { true }, { _, _ -> null }, {})
                latestActions = rememberTextAttachmentTtsUi(playback, selection, rememberScrollState()).sentenceActions
            }
        }
        composeRule.waitForIdle()
        val firstIndex = pending.removeFirst()
        assertSame("no sentence is offered before the index is ready", TtsSentenceActions.Idle, latestActions)

        composeRule.runOnIdle { text = replacement }
        composeRule.waitForIdle()
        composeRule.runOnIdle { firstIndex.run() }
        composeRule.waitForIdle()
        assertSame("the replaced document's index must not be used", TtsSentenceActions.Idle, latestActions)

        composeRule.runOnIdle { speaking = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle { while (pending.isNotEmpty()) pending.removeFirst().run() }
        composeRule.waitForIdle()
        assertSame("stopped playback must not regain actions", TtsSentenceActions.Idle, latestActions)

        composeRule.runOnIdle { speaking = true }
        composeRule.waitForIdle()
        val offered = requireNotNull(latestActions).choices("plain", replacement).map { it.excerpt.trim() }
        assertEquals(listOf("Replacement sentence.", "Last sentence."), offered)
        assertTrue("the document's index is built only once", pending.isEmpty())
    }

    /** Playback state while sentence [sentenceIndex] of [entry] is spoken. */
    private fun readerSpeakingState(
        entry: dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry,
        sessionId: Long,
        sentenceIndex: Int,
    ): TtsState.Speaking =
        TtsState.Speaking(
            sessionId = sessionId,
            chunkIndex = sentenceIndex,
            chunkCount = 2,
            messageIndex = 0,
            messageCount = 1,
            sentenceIndexWithinMessage = sentenceIndex,
            sentenceCountWithinMessage = 2,
            messagePreview = source,
            passage = TtsPassage(entry.messageIdHex, sentenceIndex, projectionId = entry.projectionId),
        )

    /** The same position as [readerSpeakingState], paused. */
    private fun readerPausedState(
        entry: dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry,
        sessionId: Long,
        sentenceIndex: Int,
    ): TtsState.Paused =
        TtsState.Paused(
            sessionId = sessionId,
            chunkIndex = sentenceIndex,
            chunkCount = 2,
            messageIndex = 0,
            messageCount = 1,
            sentenceIndexWithinMessage = sentenceIndex,
            sentenceCountWithinMessage = 2,
            messagePreview = source,
            passage = TtsPassage(entry.messageIdHex, sentenceIndex, projectionId = entry.projectionId),
        )

    /** Opens the production dialog and starts its toolbar action against the fixture foreground host. */
    private fun startReaderSession() {
        // Complete platform discovery before installing the fixture speech backend.
        appState.publishTtsResolution(TtsResolutionResult(TextToSpeech.ERROR, emptyList(), null, null))
        appState.ttsController.attachEngine(engine)
        installForegroundHost()
        val actions = TextAttachmentNativeActions({ true }) {}
        composeRule.setThemed {
            if (visible) {
                TextAttachmentReaderDialog(
                    actions,
                    candidate,
                    appState,
                    TextAttachmentSpeechContext("alice", "Alice", "message", 0),
                    loadBytes = { source.toByteArray() },
                    retryLoad = { reload -> reload() },
                    onOpenExternal = {},
                    onDismiss = { visible = false },
                )
            }
        }
        waitForBody()
        composeRule.onNodeWithContentDescription(context.getString(R.string.read_aloud)).performClick()
        composeRule.waitUntil(5_000) { appState.ttsController.state.value is TtsState.Speaking }
        val live = requireNotNull(service).get()
        live.onStartCommand(Intent(context, live::class.java), 0, 1)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(appState.ownsCurrentAccountSpeech())
    }

    /** Waits for actual reader text instead of assuming asynchronous loading has finished. */
    private fun waitForBody() {
        composeRule.waitUntil(5_000) { composeRule.onAllNodesWithText(source).fetchSemanticsNodes().isNotEmpty() }
        composeRule.waitForIdle()
    }

    /** Routes notification transport to the fixture's controller without creating another queue. */
    private fun installForegroundHost() {
        TtsPlaybackForegroundService.hostResolver = {
            object : TtsPlaybackSessionHost {
                override val controller get() = appState.ttsController

                override fun nextSentence() {
                    controller.skipNextSentence()
                }

                override fun previousSentence() {
                    controller.skipPreviousSentence()
                }

                override fun stopSession() {
                    appState.stopSpeaking()
                }
            }
        }
        service = Robolectric.buildService(TtsPlaybackForegroundService::class.java).create()
    }

    /** Delivers the posted notification action intent (with its session token URI) and drains callbacks. */
    private fun notificationAction(action: String) {
        val live = requireNotNull(service).get()
        val posted =
            requireNotNull(
                shadowOf(context.getSystemService(NotificationManager::class.java))
                    .getNotification(TtsPlaybackForegroundService.NOTIFICATION_ID),
            )
        val actionIntent =
            posted.actions
                .map { shadowOf(it.actionIntent).savedIntent }
                .first { it.action == action }
        live.onStartCommand(actionIntent, 0, 2)
        shadowOf(Looper.getMainLooper()).idle()
        composeRule.waitForIdle()
    }

    /** Provides one local account and inert draft persistence, with no network or second protocol store. */
    private fun createAppState() =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(NoDrafts),
            accountIdHexResolver = { null },
            accounts = listOf(runningLocalAccount("account", "id")),
            activeAccountRef = "account",
            preferences = context.getSharedPreferences("TextAttachmentReaderSessionTest", Context.MODE_PRIVATE),
        )

    private companion object {
        val candidate = TextAttachmentCandidate("notes.txt", "text/plain", TextAttachmentFormat.PlainText)
        const val source = "First sentence. Second sentence."
    }
}
