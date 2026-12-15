@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.audio.tts.TtsAudioFocus
import dev.ipf.whitenoise.android.audio.tts.TtsController
import dev.ipf.whitenoise.android.audio.tts.TtsPlaybackStallWatchdog
import dev.ipf.whitenoise.android.audio.tts.TtsSeekResult
import dev.ipf.whitenoise.android.audio.tts.TtsStallTimerHandle
import dev.ipf.whitenoise.android.audio.tts.TtsState
import dev.ipf.whitenoise.android.ui.TtsSentenceLayoutReporter
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentCandidate
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentFormat
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentPreview
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentReaderScreen
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentReaderState
import dev.ipf.whitenoise.android.ui.conversation.media.TextAttachmentSpeechOwner
import dev.ipf.whitenoise.android.ui.conversation.media.textAttachmentTtsEntry
import dev.ipf.whitenoise.android.ui.conversation.messages.ReaderSelectablePlainText
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberTtsHighlightProjectionResolver
import dev.ipf.whitenoise.android.ui.conversation.messages.rememberTtsReadAloudHighlightStyle
import dev.ipf.whitenoise.android.ui.conversation.messages.speakableProjection
import dev.ipf.whitenoise.android.ui.conversation.messages.ttsSentenceBoundsInWindow
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Local TTS queue with real sentence projection and fake focus, callbacks and audio output. */
internal class SpeechFollowMotionFixture {
    private val engine = TtsHighlightPlacementFixtures.ReplayEngine()
    private val controller =
        TtsController(
            audioFocus = SilentFocus,
            stallWatchdogFactory = { onStall ->
                TtsPlaybackStallWatchdog(scheduler = { _, _ -> TtsStallTimerHandle {} }, onStall = onStall)
            },
        )
    private val owner = TextAttachmentSpeechOwner(controller, { true }, { true })
    private val preview =
        TextAttachmentPreview(
            TextAttachmentCandidate("Field notes.txt", "text/plain", TextAttachmentFormat.PlainText),
            (1..40).joinToString("\n") { "Day $it brought cool winds and clear skies along the northern trail." },
        )
    private val entry = textAttachmentTtsEntry(preview, "alice", "Alice", "field-notes", 0)
    private val exposed = LinkedBlockingQueue<Int>()
    var approached = false
        private set
    var corrected = false
        private set

    /** Start the silent queue and deliver its first utterance callback. */
    fun start() {
        check(controller.speak(listOf(entry), Locale.US))
        engine.start(0)
        check(controller.state.value.sentenceCountWithinMessage > 30)
    }

    /** Normal segment completion must advance the progress bar within the same message. */
    fun advance() {
        val before = controller.state.value.messageProgressFraction
        engine.advanceTo(1)
        check(controller.state.value.messageProgressFraction > before)
    }

    /** Reposition within the same prepared queue, retaining the current session and projection. */
    fun seek(index: Int) {
        check(controller.seekToSentence(entry.messageIdHex, index, entry.projectionId) == TtsSeekResult.Repositioned)
        val passage = controller.state.value.passage
        check(passage?.sentenceIndex == index)
    }

    /** Wait off the UI thread for post-scroll exposure, not just a queued scroll command. */
    fun awaitExposure(index: Int) {
        check(exposed.poll(6, TimeUnit.SECONDS) == index) { "Sentence $index did not enter the viewport" }
    }

    /** Render the real attachment reader and its resume-follow button. */
    @Composable
    fun Reader() {
        val state = rememberSpeechState()
        TextAttachmentReaderScreen(
            candidate = preview.candidate,
            state = TextAttachmentReaderState.Ready(preview),
            onDismiss = {},
            onRetry = {},
            onCopy = {},
            onReadAloud = { start() },
            onOpenExternal = null,
            onSave = null,
            onShare = null,
            transport = { Transport(state) },
            playback = owner.playback(entry, state) {},
        )
    }

    /** Force remount of a tall row below earlier history, then follow progress within that row. */
    @Composable
    fun Transcript() {
        val state = rememberSpeechState()
        val list = rememberLazyListState()
        val handle = rememberConversationTtsFollowHandle("field-notes")
        val layouts = handle.sentenceLayouts
        Column(Modifier.fillMaxSize()) {
            Transport(state)
            LazyColumn(
                state = list,
                reverseLayout = true,
                modifier =
                    Modifier.fillMaxSize().onGloballyPositioned { layouts.updateViewportBounds(it.boundsInWindow()) },
            ) {
                items(ROW_INDEX, key = { "later-$it" }) { index ->
                    Text("Trail update ${ROW_INDEX - index}", Modifier.fillMaxWidth().padding(20.dp))
                }
                item(key = entry.messageIdHex) { Passage(state, layouts) }
                item { Text("First day on the trail", Modifier.padding(20.dp)) }
            }
        }
        Follow(state, list, handle)
    }

    /** Report actual window bounds using the rendered leaf and the queue's prepared speech. */
    @Composable
    private fun Passage(
        state: TtsState,
        layouts: ConversationTtsSentenceLayoutRegistry,
    ) {
        val row = remember { Any() }
        val id = entry.messageIdHex
        DisposableEffect(layouts, row) {
            layouts.mountRow(id, row)
            onDispose { layouts.unmountRow(id, row) }
        }
        val target = state.conversationFollowTargetOrNull() ?: return
        val resolver =
            rememberTtsHighlightProjectionResolver(
                remember { entry.speakableProjection() },
                controller.preparedSpeechFor(id, entry.projectionId),
            ) ?: return
        val report: TtsSentenceLayoutReporter =
            remember<TtsSentenceLayoutReporter>(target, resolver, row) {
                { leaf, text, layout, position ->
                    val mapped = resolver.sentenceLayoutFor(target.sentenceIndex, leaf, text)
                    if (mapped == null || layout == null || position == null) {
                        layouts.clear(target, row, leaf)
                    } else {
                        ttsSentenceBoundsInWindow(layout, position, mapped.renderedRanges)?.let { bounds ->
                            layouts.report(
                                ConversationTtsSentenceLayoutReport(
                                    target,
                                    row,
                                    leaf,
                                    bounds,
                                    mapped.coverage,
                                    mapped.expectedCoverage,
                                ),
                            )
                        }
                    }
                }
            }
        val colors = MaterialTheme.colorScheme
        Surface(Modifier.fillMaxWidth().padding(16.dp)) {
            ReaderSelectablePlainText(
                text = preview.text,
                onSelectableTextLayoutChanged = { _, _, _ -> },
                leafId = "plain",
                highlightResolver = state.passage?.let { resolver.resolverFor(it, id) },
                highlightStyle =
                    rememberTtsReadAloudHighlightStyle(
                        colors.surface,
                        colors.onSurface,
                        colors.outlineVariant,
                        colors.tertiary,
                        isAmoledSurfaceTheme(),
                    ),
                sentenceLayoutReporter = report,
            )
        }
    }

    /** Drive the production policy, writer, bounded remount and measured correction for the synthetic row. */
    @Composable
    private fun Follow(
        state: TtsState,
        list: LazyListState,
        handle: ConversationTtsFollowHandle,
    ) {
        val coordinator =
            remember(list) {
                ConversationScrollCoordinator(
                    LazyListConversationScrollWriter(list),
                    ConversationScrollMode.ReadingHistory(null, 0),
                )
            }
        val policy = handle.policy
        LaunchedEffect(state.conversationFollowSignal(), handle.retryGeneration) {
            policy.observe(state, ownsSession = true)
            val request = policy.claimPendingRequest() ?: return@LaunchedEffect
            val target = request.target
            val succeeded =
                followTtsTargetInViewport(
                    target = target,
                    direction = request.direction,
                    anchorAtTop = request.anchorAtTop,
                    itemKey = entry.messageIdHex,
                    targetIndex = ROW_INDEX,
                    estimatedItemHeightPx = null,
                    listState = list,
                    scrollCoordinator = coordinator,
                    sentenceLayouts = handle.sentenceLayouts,
                    claimPreposition = { policy.claimPreposition(target).also { if (it) approached = true } },
                    claimCorrectiveScroll = { policy.claimCorrectiveScroll(target).also { if (it) corrected = true } },
                    resolveTargetIndex = { ROW_INDEX },
                    isCurrentTarget = {
                        val current = controller.state.value.conversationFollowTargetOrNull()
                        policy.isCurrentTarget(target) && current == target
                    },
                    currentScrollAnchor = {
                        with(list) {
                            ConversationScrollAnchor(firstVisibleItemIndex, firstVisibleItemScrollOffset, null, null)
                        }
                    },
                )
            if (succeeded) {
                policy.onFollowSucceeded(target)
                exposed.add(target.sentenceIndex)
            } else {
                handle.retryFailedFollowAttempt(target)
            }
        }
    }

    /** Show the preparing state until the fake engine starts. */
    @Composable
    private fun Transport(state: TtsState) {
        TtsTransportBarContent(
            state = if (state is TtsState.Idle) TtsState.Preparing(state) else state,
            rateOverride = null,
            activeRate = 1f,
            onPause = { controller.pause() },
            onResume = { controller.resume() },
            onPreviousSentence = { controller.skipPreviousSentence() },
            onNextSentence = { controller.skipNextSentence() },
            onPreviousMessage = {},
            onNextMessage = {},
            onRateSelected = {},
            onStop = { controller.stop() },
        )
    }

    /** Keep the last recording frame intact until the view leaves composition. */
    @Composable
    private fun rememberSpeechState(): TtsState {
        DisposableEffect(controller) {
            controller.attachEngine(engine)
            onDispose {
                controller.stop()
                controller.detachEngine()
            }
        }
        return controller.state.collectAsState().value
    }

    private object SilentFocus : TtsAudioFocus {
        override fun acquire(
            onFocusLoss: () -> Unit,
            onOwnerSurrender: () -> Unit,
        ) = true

        override fun release() = Unit
    }

    private companion object {
        const val ROW_INDEX = 24
    }
}
