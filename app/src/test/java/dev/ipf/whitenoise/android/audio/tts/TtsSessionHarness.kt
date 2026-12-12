package dev.ipf.whitenoise.android.audio.tts

import android.speech.tts.TextToSpeech
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.whitenoise.android.audio.FakeNoisyRoutes
import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.state.canonicalTimelineRecords
import dev.ipf.whitenoise.android.state.localTimelineMessage
import dev.ipf.whitenoise.android.state.projectedTimelineMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

/**
 * Session-level fixture shared by the read-aloud paging tests: the real
 * controller, queue, and chunker, with only the speech engine, the audio focus
 * owner, and the conversation pager faked.
 */
internal class SessionHarness(
    testScope: TestScope,
    dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScope.testScheduler),
    preparationDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    val engine = FakeSessionEngine()
    val focus = FakeSessionFocus()
    val noisyRoutes = FakeNoisyRoutes()
    val controller =
        TtsController(
            audioFocus = focus,
            maxChunkLength = 4_000,
            preparationDispatcher = preparationDispatcher,
            noisyRoutes = noisyRoutes,
        )
    val pager = FakeHistoryPager()
    var pagerAvailable = true

    // Not backgroundScope: this coroutines-test version does not advance
    // background tasks through advanceUntilIdle, page jobs would starve.
    val session =
        TtsHistorySession(
            controller = controller,
            scope = CoroutineScope(dispatcher + SupervisorJob()),
            resolvePager = { _, _ -> pager.takeIf { pagerAvailable } },
            preparationDispatcher = dispatcher,
        )

    init {
        controller.attachEngine(engine)
    }

    val state: TtsState get() = controller.state.value
    val speakingState: TtsState.Speaking get() = controller.state.value as TtsState.Speaking
    val pausedState: TtsState.Paused get() = controller.state.value as TtsState.Paused
    val edgeState: TtsHistoryEdgeState? get() = session.edgeState.value
    val queuedIds: List<String> get() = controller.queuedMessageIds()

    fun loadTimeline(vararg ids: String) {
        pager.loaded += ids.map(::record)
    }

    fun loadRecord(
        id: String,
        sentences: Int = 1,
    ) = pager.loaded.add(record(id, sentences))

    /** Appends a speakable row the engine has NOT projected yet. */
    fun loadLocalOnlyRow(id: String) {
        pager.localOnlyIds += id
        pager.loaded += record(id)
    }

    fun addOlderPage(vararg ids: String) = pager.olderPages.addLast(ids.map(::record))

    fun addNewerPage(vararg ids: String) = pager.newerPages.addLast(ids.map(::record))

    fun addOlderSentencePage(
        id: String,
        sentences: Int,
    ) = pager.olderPages.addLast(listOf(record(id, sentences)))

    fun addNewerSentencePage(
        id: String,
        sentences: Int,
    ) = pager.newerPages.addLast(listOf(record(id, sentences)))

    fun addUnspeakableOlderPage(vararg ids: String) = pager.olderPages.addLast(ids.map(::unspeakableRecord))

    fun addUnspeakableNewerPage(vararg ids: String) = pager.newerPages.addLast(ids.map(::unspeakableRecord))

    fun gateOlderLoad(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { pager.loadOlderGate = it }

    fun gateNewerLoad(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { pager.loadNewerGate = it }

    fun speakConversation(vararg ids: String) = speakEntries(ids.map(::entry))

    fun speakEntry(
        id: String,
        sentences: Int = 1,
    ) = speakEntries(listOf(entry(id, sentences)))

    fun speakEntries(entries: List<TtsSpeakableEntry>) {
        check(controller.speak(entries, Locale.US)) { "speak must start" }
        session.onConversationSessionStarted("account", "group")
    }

    fun completeAllSpeaking() {
        var next = 0
        while (controller.state.value is TtsState.Speaking) engine.complete(next++)
    }

    /**
     * Generation of every spoken utterance, in order. Each restart, requeue, or
     * completion advances it, so this is what tells "played straight through"
     * apart from "replayed something".
     */
    fun spokenGenerations(): List<Long> = engine.spoken.map { utteranceGeneration(it.utteranceId) }

    /** Text of every spoken utterance, in order. */
    fun spokenTexts(): List<String> = engine.spokenTexts()

    fun lastSpokenText(): String = engine.lastSpokenText()

    fun lastSpokenTexts(count: Int): List<String> = engine.lastSpokenTexts(count)

    fun entry(
        id: String,
        sentences: Int = 1,
    ): TtsSpeakableEntry =
        TtsSpeakableEntry(
            senderKey = "s-$id",
            senderDisplayName = "N$id",
            text = speakableText(id, sentences),
            messageIdHex = id,
            timelineAt = timelinePosition(id),
        )

    fun record(
        id: String,
        sentences: Int = 1,
    ): AppMessageRecordFfi {
        pager.speakableTextById[id] = speakableText(id, sentences)
        return rawRecord(id, speakableText(id, sentences))
    }

    fun unspeakableRecord(id: String): AppMessageRecordFfi = rawRecord(id, speakableText(id, sentences = 1))

    private fun speakableText(
        id: String,
        sentences: Int,
    ): String =
        buildString {
            append("Text $id.")
            for (sentence in 2..sentences) append(" More $id $sentence.")
        }

    private fun utteranceGeneration(utteranceId: String): Long {
        val stamped = utteranceId.removePrefix("whitenoise.tts.")
        return stamped.substringBefore('.').toLong()
    }

    /** Builds a received plain-text message record with the given id and body. */
    private fun rawRecord(
        id: String,
        plaintext: String,
    ): AppMessageRecordFfi =
        AppMessageRecordFfi(
            invalidated = false,
            messageIdHex = id,
            direction = "received",
            groupIdHex = "group",
            sender = "s-$id",
            plaintext = plaintext,
            contentTokens =
                MarkdownDocumentFfi(
                    truncated = false,
                    blocks = emptyList(),
                    blankLinesBefore = byteArrayOf(),
                ),
            kind = 9uL,
            tags = emptyList(),
            sourceEpoch = null,
            retentionSeconds = null,
            retentionExpiresAt = null,
            recordedAt = timelinePosition(id),
            receivedAt = 1uL,
            sticker = null,
        )

    // Fake ids carry their timeline order in their digits, so recovery
    // direction decisions mirror the production timestamp comparison.
    private fun timelinePosition(id: String): ULong = id.filter(Char::isDigit).toULongOrNull() ?: 1uL
}

internal class FakeHistoryPager : TtsHistoryPager {
    val loaded = mutableListOf<AppMessageRecordFfi>()
    val localOnlyIds = mutableSetOf<String>()
    val olderPages = ArrayDeque<List<AppMessageRecordFfi>>()
    val newerPages = ArrayDeque<List<AppMessageRecordFfi>>()
    val speakableTextById = mutableMapOf<String, String>()
    var failNextOlderLoads = 0
    var failNextNewerLoads = 0
    var loadOlderCalls = 0
    var loadNewerCalls = 0
    var projectSpeakableCalls = 0

    // Suspend the matching load after counting the call, so a test can hold
    // a page job genuinely in flight instead of merely scheduled.
    var loadOlderGate: CompletableDeferred<Unit>? = null
    var loadNewerGate: CompletableDeferred<Unit>? = null

    // Runs synchronously inside ensureLoaded, from the job's own stack.
    var onEnsureLoaded: (() -> Unit)? = null

    // Runs before each projection, letting a test inject a live arrival
    // mid-walk.
    var onProjectSpeakable: ((String) -> Unit)? = null

    override val hasMoreBefore: Boolean get() = olderPages.isNotEmpty()
    override val hasMoreAfter: Boolean get() = newerPages.isNotEmpty()

    // Routed through the production filter, like the real pager: the loaded
    // window interleaves local-only rows with projected ones and only the
    // projected ids survive reconciliation.
    override fun timelineRecords(): List<AppMessageRecordFfi> =
        canonicalTimelineRecords(
            loaded.map { record ->
                if (record.messageIdHex in localOnlyIds) {
                    localTimelineMessage(record)
                } else {
                    projectedTimelineMessage(record)
                }
            },
        )

    override suspend fun loadOlder(): Boolean {
        loadOlderCalls += 1
        loadOlderGate?.await()
        val failing = failNextOlderLoads > 0
        if (failing) failNextOlderLoads -= 1
        val page = if (failing) null else olderPages.removeFirstOrNull()
        page?.let { loaded.addAll(0, it) }
        return page != null
    }

    override suspend fun loadNewer(): Boolean {
        loadNewerCalls += 1
        loadNewerGate?.await()
        val failing = failNextNewerLoads > 0
        if (failing) failNextNewerLoads -= 1
        val page = if (failing) null else newerPages.removeFirstOrNull()
        page?.let(loaded::addAll)
        return page != null
    }

    // Mirrors the production two-direction recovery: page toward the
    // target's timeline position until present or that side is exhausted.
    override suspend fun ensureLoaded(
        messageIdHex: String,
        timelineAt: ULong,
    ): Boolean {
        onEnsureLoaded?.invoke()
        while (loaded.none { it.messageIdHex == messageIdHex }) {
            val advanced =
                when {
                    loaded.isEmpty() -> false
                    timelineAt < loaded.first().recordedAt -> loadOlder()
                    timelineAt > loaded.last().recordedAt -> loadNewer()
                    else -> false
                }
            if (!advanced) break
        }
        return loaded.any { it.messageIdHex == messageIdHex }
    }

    override suspend fun projectSpeakable(record: AppMessageRecordFfi): TtsSpeakableEntry? {
        projectSpeakableCalls += 1
        onProjectSpeakable?.invoke(record.messageIdHex)
        return speakableTextById[record.messageIdHex]?.let { text ->
            TtsSpeakableEntry(
                senderKey = record.sender,
                senderDisplayName = "N${record.messageIdHex}",
                text = text,
                messageIdHex = record.messageIdHex,
                timelineAt = record.recordedAt,
            )
        }
    }
}

internal class FakeSessionEngine(
    private val speakResult: Int = TextToSpeech.SUCCESS,
    languageResult: Int = TextToSpeech.LANG_AVAILABLE,
    private val scriptedEffectiveLocales: ArrayDeque<Locale>? = null,
) : TtsSpeechEngine {
    data class Spoken(
        val text: String,
        val utteranceId: String,
    )

    val spoken = CopyOnWriteArrayList<Spoken>()
    var startCallback: ((String?) -> Unit)? = null
    var completionCallback: ((String?) -> Unit)? = null
    var errorCallback: ((String?, Int) -> Unit)? = null
    var rangeCallback: ((String?, Int, Int, Int) -> Unit)? = null
    var stopCallback: ((String?, Boolean) -> Unit)? = null

    /** The thread of each language change, in order. */
    val languageThreads = CopyOnWriteArrayList<Thread>()

    /** One engine call a test holds, as a slow engine connection would: [started] opens on entry, [release] ends it. */
    class Hold {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)

        /** Waits for [release], failing the call, and with it the test, if the test never opens it. */
        fun await() = release.awaitSignal("the held engine call was never released")
    }

    private val nextLanguageHold = AtomicReference<Hold?>()
    private val nextSilenceHold = AtomicReference<Hold?>()

    /** Holds only the next language change, so later ones, such as a replacement start's, run straight through. */
    fun holdNextLanguageChange(): Hold = Hold().also(nextLanguageHold::set)

    /** Holds the next start's language change where it waits for silence, before it checks it is still current. */
    fun holdNextSilenceWait(): Hold = Hold().also(nextSilenceHold::set)

    /** What the engine answers to a language change. */
    @Volatile
    var languageStatus = languageResult

    /** The last locale requested through [setLanguage]. */
    @Volatile
    var locale: Locale? = null

    /** Speech rates applied through [setSpeechRate], in order. */
    val appliedRates = CopyOnWriteArrayList<Float>()

    /** Language changes and stops, in the order the engine received them. */
    val calls = CopyOnWriteArrayList<String>()

    val stopCalls: Int get() = calls.count { it == "stop" }

    @Volatile
    private var appliedLocale: Locale? = null

    /** The language the last accepted language change applied, as the Android adapter reports it. */
    override var effectiveLocale: Locale?
        get() = if (scriptedEffectiveLocales != null) scriptedEffectiveLocales.removeFirstOrNull() else appliedLocale
        set(value) {
            appliedLocale = value
        }

    /** Answers [languageStatus], recording the calling thread and waiting on a hold from [holdNextLanguageChange]. */
    override fun setLanguage(locale: Locale): Int {
        this.locale = locale
        calls += "language"
        languageThreads += Thread.currentThread()
        nextLanguageHold.getAndSet(null)?.let { hold ->
            hold.started.countDown()
            hold.await()
        }
        return languageStatus.also { if (it >= TextToSpeech.LANG_AVAILABLE) appliedLocale = locale }
    }

    /** Waits on a hold from [holdNextSilenceWait], then applies [locale] only if [isCurrent] still allows it. */
    override fun setLanguageWhenSilent(
        locale: Locale,
        isCurrent: () -> Boolean,
    ): Int {
        nextSilenceHold.getAndSet(null)?.let { hold ->
            hold.started.countDown()
            hold.await()
        }
        return if (isCurrent()) setLanguage(locale) else TextToSpeech.ERROR
    }

    override fun setSpeechRate(rate: Float) {
        appliedRates += rate
    }

    override fun setCallbacks(
        onStart: (String?) -> Unit,
        onDone: (String?) -> Unit,
        onError: (String?, Int) -> Unit,
        onRangeStart: (String?, Int, Int, Int) -> Unit,
        onStop: (String?, Boolean) -> Unit,
    ) {
        startCallback = onStart
        completionCallback = onDone
        errorCallback = onError
        rangeCallback = onRangeStart
        stopCallback = onStop
    }

    override fun clearCallbacks() {
        startCallback = null
        completionCallback = null
        errorCallback = null
        rangeCallback = null
        stopCallback = null
    }

    override fun speak(
        text: String,
        utteranceId: String,
    ): Int {
        spoken += Spoken(text, utteranceId)
        return speakResult
    }

    /** Records the stop. */
    override fun stop() {
        calls += "stop"
    }

    fun start(index: Int) = startCallback?.invoke(spoken[index].utteranceId) ?: Unit

    fun complete(index: Int) = completionCallback?.invoke(spoken[index].utteranceId) ?: Unit

    fun completeLast() = complete(spoken.lastIndex)

    fun fail(
        index: Int,
        errorCode: Int,
    ) = errorCallback?.invoke(spoken[index].utteranceId, errorCode) ?: Unit

    fun range(
        index: Int,
        start: Int,
        end: Int,
        frame: Int = 0,
    ) = rangeCallback?.invoke(spoken[index].utteranceId, start, end, frame) ?: Unit

    fun stopped(
        index: Int,
        interrupted: Boolean = true,
    ) = stopCallback?.invoke(spoken[index].utteranceId, interrupted) ?: Unit

    fun spokenTexts(): List<String> = spoken.map(Spoken::text)

    fun lastSpokenText(): String = spoken.last().text

    fun lastSpokenTexts(count: Int): List<String> = spoken.takeLast(count).map(Spoken::text)
}

internal class FakeSessionFocus(
    private val acquireResults: ArrayDeque<Boolean> = ArrayDeque(),
) : TtsAudioFocus {
    var acquires = 0
        private set
    var releases = 0
        private set
    private var onFocusLoss: (() -> Unit)? = null
    private var onOwnerSurrender: (() -> Unit)? = null

    /** Whether the next focus requests are granted, as Android may refuse one. */
    var grants = true

    /** Records the request and its loss callbacks, and answers [grants]. */
    override fun acquire(
        onFocusLoss: () -> Unit,
        onOwnerSurrender: () -> Unit,
    ): Boolean {
        acquires += 1
        this.onFocusLoss = onFocusLoss
        this.onOwnerSurrender = onOwnerSurrender
        return acquireResults.removeFirstOrNull() ?: grants
    }

    override fun release() {
        releases += 1
    }

    /** Delivers a transient focus loss to the latest holder. */
    fun loseFocus() {
        onFocusLoss?.invoke()
    }

    /** Delivers a permanent loss or in-app surrender to the latest holder. */
    fun surrender() {
        onOwnerSurrender?.invoke()
    }
}

/**
 * Controller-level fixture pairing the real [TtsController] with fake engine and focus.
 * Defaults to a deterministic test clock so start callbacks do not rely on Android's platform clock.
 */
internal class ControllerHarness(
    val engine: FakeSessionEngine = FakeSessionEngine(),
    val focus: FakeSessionFocus = FakeSessionFocus(),
    maxChunkLength: Int = 4_000,
    speechRate: () -> Float = { 1f },
    clock: () -> Long = { 0L },
) {
    val controller =
        TtsController(
            audioFocus = focus,
            maxChunkLength = maxChunkLength,
            speechRate = speechRate,
            clock = clock,
        )

    init {
        controller.attachEngine(engine)
    }

    val state: TtsState get() = controller.state.value
    val speakingState: TtsState.Speaking get() = controller.state.value as TtsState.Speaking
    val pausedState: TtsState.Paused get() = controller.state.value as TtsState.Paused
}

internal fun runSessionTest(
    preparationDispatcher: CoroutineDispatcher = Dispatchers.Default,
    block: suspend TestScope.(SessionHarness) -> Unit,
) = runTest { block(SessionHarness(this, preparationDispatcher = preparationDispatcher)) }

internal fun startedQueue(vararg messages: TtsQueuedMessage): TtsQueueHarness =
    TtsQueueHarness().apply {
        queue.start(messages.toList())
    }

internal val TtsQueueHarness.state: TtsState get() = queue.state.value

internal val TtsQueueHarness.speakingState: TtsState.Speaking get() = queue.state.value as TtsState.Speaking

internal val TtsQueueHarness.pausedState: TtsState.Paused get() = queue.state.value as TtsState.Paused

internal val TtsQueueHarness.lastSpokenText: String get() = enqueued.last().first.text

internal fun TtsQueueHarness.enqueuedIndices(): List<Int> = enqueued.map { it.first.index }

internal fun TtsQueueHarness.lastEnqueuedIndices(count: Int) = enqueued.takeLast(count).map { it.first.index }

internal fun TtsQueueHarness.complete(vararg positions: Int) = positions.forEach { queue.onDone(utteranceId(it)) }

internal fun TtsQueueHarness.range(
    start: Int,
    end: Int,
    position: Int = 0,
    frame: Int = 0,
) = queue.onRangeStart(utteranceId(position), start, end, frame)

internal fun TtsQueueHarness.rangeHalf(position: Int = 0) {
    val len = spokenTextLength(position)
    range(start = len / 2, end = len, position = position)
}

internal fun TtsQueueHarness.replaceWith(
    targetMessageIdHex: String,
    targetSentence: TtsWindowSentenceTarget = TtsWindowSentenceTarget.First,
    vararg window: TtsQueuedMessage,
): Boolean =
    queue.replaceWindow(
        window = window.toList(),
        targetMessageIdHex = targetMessageIdHex,
        targetSentence = targetSentence,
    )

internal fun anonymousMessage(
    vararg sentences: String,
    id: String = "",
): TtsQueuedMessage = queuedMessage("", "", id, *sentences)

internal fun aliceMessage(
    vararg sentences: String,
    id: String = "",
): TtsQueuedMessage = queuedMessage("alice", "Alice", id, *sentences)

internal fun bobMessage(
    vararg sentences: String,
    id: String = "",
): TtsQueuedMessage = queuedMessage("bob", "Bob", id, *sentences)

internal fun carolMessage(
    vararg sentences: String,
    id: String = "",
): TtsQueuedMessage = queuedMessage("carol", "Carol", id, *sentences)

private fun queuedMessage(
    senderKey: String,
    senderDisplayName: String,
    id: String,
    vararg sentences: String,
): TtsQueuedMessage {
    val message = ttsMessage(senderKey, senderDisplayName, *sentences)
    return if (id.isEmpty()) message else message.copy(messageIdHex = id)
}
