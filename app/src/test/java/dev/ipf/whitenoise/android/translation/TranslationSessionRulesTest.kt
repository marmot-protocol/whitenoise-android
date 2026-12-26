package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.marmotkit.TimelineEditSummaryFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineRemoveReasonFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.state.DisappearingMessageSweep.FOREGROUND_SWEEP_MAX_DELAY_MS
import dev.ipf.whitenoise.android.state.publishTimelineFromIndexes
import dev.ipf.whitenoise.android.state.timelineRecord
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptPhase
import dev.ipf.whitenoise.android.ui.conversation.media.AudioTranscriptUi
import dev.ipf.whitenoise.android.ui.conversation.media.VoiceTranscriptionScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The rules of [ConversationTranslationSession] as one table. Each row takes one message, the selected reply, through
 * a path that can drop translations, and names what must be left: the parts that are still translated, those that show
 * the translation, and the language that the composer suggests for the reply. That is asked twice, the second time
 * beside a recent message in another language, because only a reply that says nothing may take that one. The
 * controller and both observers of the conversation route are the real ones.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class TranslationSessionRulesTest {
    /** What a path leaves of the message. Its caption is [CAPTION] and its recordings are numbered from 0. */
    private data class Left(
        val translated: Set<String>,
        val shown: Set<String>,
        val suggested: Suggested,
    )

    /** What the composer suggests for the reply, [alone] and [besideRecent] message in the language [RECENT]. */
    private data class Suggested(
        val alone: String?,
        val besideRecent: String?,
    )

    /** Whether the message disappears, and whether its deadline is known. */
    private enum class Disappears { NEVER, AT_DEADLINE, ONCE_READ }

    /** One path. [languages] are those of the message's [CAPTION], when it has one, and of its recordings. */
    private class Path(
        val name: String,
        val languages: Map<String, String>,
        val left: Left,
        val disappears: Disappears = Disappears.NEVER,
        val replyFirst: Boolean = true,
        val walk: suspend Conversation.() -> Unit,
    )

    private val french = Suggested("fr", "fr")

    /** The reply's language is known, but there is no single one that the composer can suggest. */
    private val none = Suggested(null, null)
    private val nothingKnown = Suggested(null, RECENT)

    private val same = mapOf(CAPTION to "fr", "0" to "fr")
    private val different = mapOf(CAPTION to "fr", "0" to "de")
    private val withoutCaption = mapOf("0" to "fr", "1" to "de")
    private val threeParts = mapOf(CAPTION to "fr", "0" to "fr", "1" to "de")
    private val typed = mapOf(CAPTION to "fr")
    private val recordings = Array(MAX_RENDITIONS) { "$it" }

    /** Leaving the screen or the loaded rows changes neither what is translated nor what is suggested. */
    private val leaving =
        listOf(
            Path("on screen, one language", same, kept(french, CAPTION, "0")) { tap() },
            Path("on screen, two languages", different, kept(none, CAPTION, "0")) { tap() },
            Path("scrolled away, one language", same, kept(french, CAPTION, "0")) {
                tap()
                scrollAway()
            },
            Path("scrolled away, two languages", different, kept(none, CAPTION, "0")) {
                tap()
                scrollAway()
            },
            Path("scrolled away in the other order", different, kept(none, CAPTION, "0")) {
                tap()
                scrollAway("0", CAPTION)
            },
            Path("scrolled away and back", different, kept(none, CAPTION, "0")) {
                tap()
                scrollAway()
                scrollBack()
            },
            Path("no caption, on screen", withoutCaption, kept(none, "0", "1")) { tap() },
            Path("no caption, scrolled away", withoutCaption, kept(none, "0", "1")) {
                tap()
                scrollAway()
            },
            Path("a transcript hidden after choosing the reply", different, kept(none, CAPTION, "0")) {
                tap()
                scrollAway("0")
            },
            Path("a transcript hidden before", different, kept(none, CAPTION, "0"), replyFirst = false) {
                tap()
                scrollAway("0")
                reply()
            },
            Path("partly translated", different, kept(french, CAPTION)) { tap(CAPTION) },
            Path("partly translated and scrolled away", different, kept(french, CAPTION)) {
                tap(CAPTION)
                scrollAway()
            },
            Path("paged out, one language", same, kept(french, CAPTION, "0")) {
                tap()
                pageAway()
            },
            Path("paged out, two languages", different, kept(none, CAPTION, "0")) {
                tap()
                pageAway()
            },
            Path("paged out and back", different, kept(none, CAPTION, "0")) {
                tap()
                pageAway()
                pageBack()
            },
            Path("typed text alone, paged out", typed, kept(french)) {
                tap()
                pageAway()
            },
            Path("the original chosen, paged out and back", same, Left(setOf(CAPTION, "0"), emptySet(), french)) {
                tap()
                toggle()
                pageAway()
                pageBack()
            },
        )

    /** A full cache gives up others before the message that was asked for, and the suggestion does not notice. */
    private val room =
        listOf(
            Path("Translate on a partly translated message", same, kept(french, CAPTION, "0")) {
                tap(CAPTION)
                fillTheScreen()
                tap()
            },
            Path("the same with two languages", different, kept(none, CAPTION, "0")) {
                tap(CAPTION)
                fillTheScreen()
                tap()
            },
            Path("a caption too many", (recordings + CAPTION).associateWith { "fr" }, kept(french, *recordings)) {
                tap()
            },
            Path("automatic work replaces nothing on screen", same, kept(french, CAPTION)) {
                tap(CAPTION)
                fillTheScreen()
                translateAutomatically()
            },
            Path("automatic work replaces what is off screen", same, kept(french, CAPTION, "0")) {
                fillTheScreen()
                othersScrollAway()
                translateAutomatically()
            },
            Path("another message is asked for", different, kept(none, "0")) {
                tap()
                fillTheScreen()
                tapAnother()
            },
            Path("another message is asked for after this one again", different, kept(none, CAPTION, "0")) {
                tap()
                fillTheScreen()
                tap()
                tapAnother()
            },
            Path("both parts are given up", different, kept(none)) {
                tap()
                scrollAway()
                fillTheScreen()
                tapAnother()
                tapAnother()
            },
            Path("a hidden part of the same message goes first", threeParts, kept(none, CAPTION, "1")) {
                tap(CAPTION, "0")
                scrollAway("0")
                fillTheScreen()
                tap(CAPTION, "1")
            },
            Path("a tap beats the original that a hidden part remembers", same, kept(french, CAPTION, "0")) {
                tap()
                toggle()
                fillTheScreen()
                tapAnother()
                scrollAway("0")
                othersScrollAway()
                tap(CAPTION)
            },
        )

    /** What shows that the message or a part of it is over ends its translation and its say in the suggestion. */
    private val ending =
        listOf(
            Path("edited on screen", different, kept(nothingKnown)) {
                tap()
                edit()
            },
            Path("edited after one part was given up", different, kept(nothingKnown)) {
                tap()
                fillTheScreen()
                tapAnother()
                edit()
            },
            Path("removed after scrolling away", same, kept(nothingKnown)) {
                tap()
                scrollAway()
                removeMessage()
            },
            Path("deadline while loaded", same, kept(nothingKnown), Disappears.AT_DEADLINE) {
                tap()
                scrollAway()
                passDeadline()
            },
            Path("deadline while paged out", same, kept(nothingKnown), Disappears.AT_DEADLINE) {
                tap()
                pageAway()
                passDeadline()
            },
            Path("typed text alone, paged out before its deadline", typed, kept(french), Disappears.AT_DEADLINE) {
                tap()
                pageAway()
            },
            Path("typed text alone, deadline while paged out", typed, kept(nothingKnown), Disappears.AT_DEADLINE) {
                tap()
                pageAway()
                passDeadline()
            },
            Path("paged out before the deadline is known", same, kept(nothingKnown), Disappears.ONCE_READ) {
                tap()
                pageAway()
            },
            Path("one transcript deleted", different, kept(french, CAPTION)) {
                tap()
                deleteTranscript(0)
            },
            Path("one transcript replaced", different, kept(french, CAPTION)) {
                tap()
                storeTranscript("0", "it spoken")
            },
            Path("one transcript deleted after it made room", different, kept(french, CAPTION)) {
                tap("0")
                tap(CAPTION)
                fillTheScreen()
                tapAnother()
                deleteTranscript(0)
            },
            Path("missing from its place, not known to be removed", same, kept(french)) {
                tap()
                scrollAway()
                loadWithoutIt()
            },
        )

    /** What each kind of missing knowledge does to the suggestion. */
    private val knowing =
        listOf(
            Path("nothing translated yet", different, kept(nothingKnown)) {},
            Path("the only language not recognized", mapOf(CAPTION to UNRECOGNIZED), kept(nothingKnown, CAPTION)) {
                tap()
            },
            Path("one language not recognized", same + ("0" to UNRECOGNIZED), kept(french, CAPTION, "0")) { tap() },
            Path("a language that cannot be written", mapOf(CAPTION to UNWRITABLE), kept(none, CAPTION)) { tap() },
            Path("the same, paged out", mapOf(CAPTION to UNWRITABLE), kept(none)) {
                tap()
                pageAway()
            },
            Path("one of two languages cannot be written", same + ("0" to UNWRITABLE), kept(none, CAPTION, "0")) {
                tap()
            },
            Path("the only transcript deleted", mapOf("0" to "fr"), kept(nothingKnown)) {
                tap()
                deleteTranscript(0)
            },
            Path("the only transcript deleted after it made room", mapOf("0" to "fr"), kept(nothingKnown)) {
                tap()
                scrollAway()
                fillTheScreen()
                tapAnother()
                deleteTranscript(0)
            },
            Path("one transcript deleted while paged out", different, kept(french)) {
                tap()
                pageAway()
                deleteTranscript(0)
            },
        )

    /** Walks every path and reports all that leave something else than the table says. */
    @Test
    fun everyPathLeavesWhatTheRulesSay() {
        val broken =
            (leaving + room + ending + knowing).mapNotNull { path ->
                val left = leftAfter(path)
                "${path.name}: expected ${path.left}, was $left".takeIf { left != path.left }
            }
        assertEquals("", broken.joinToString("\n"))
    }

    /** These parts are still translated, all of them shown, and the composer suggests [suggested]. */
    private fun kept(
        suggested: Suggested,
        vararg parts: String,
    ) = Left(parts.toSet(), parts.toSet(), suggested)

    /** Walks one [path] in a fresh conversation. */
    private fun leftAfter(path: Path): Left {
        lateinit var left: Left
        runTest {
            val conversation = Conversation(this, path)
            try {
                conversation.open()
                path.walk(conversation)
                left = conversation.left()
            } finally {
                conversation.controller.onCleared()
            }
        }
        return left
    }

    /** A loaded conversation with the message of [path], and enough other messages to fill the translation cache. */
    private class Conversation(
        private val test: TestScope,
        private val path: Path,
    ) {
        private var clockMillis = 10_000_000L
        private var othersAsked = 0
        private val message =
            timelineRecord(MESSAGE, timelineAt = 1_000uL).copy(
                plaintext = path.languages[CAPTION]?.let { "$it text" }.orEmpty(),
                retentionSeconds = 60uL.takeIf { path.disappears == Disappears.ONCE_READ },
                retentionExpiresAt = DEADLINE_SECONDS.takeIf { path.disappears == Disappears.AT_DEADLINE },
            )
        private val others =
            List(OTHERS) {
                timelineRecord(rowId(it), timelineAt = 2_000uL + it.toULong(), plaintext = "$RECENT text $it")
            }
        val controller = conversationController(clockMillis = { clockMillis })
        private val session =
            translationTestSession(test.backgroundScope, detectIncoming = {
                it.substringBefore(' ').takeUnless(UNRECOGNIZED::equals)
            }) { "EN:$it" }
        private lateinit var parts: Map<String, TranslationSource>
        private lateinit var otherSources: List<TranslationSource>

        /** Loads the newest rows, stores the transcripts, follows the route as the screen does and picks the reply. */
        suspend fun open() {
            load(listOf(message) + others)
            if (path.disappears == Disappears.AT_DEADLINE) {
                controller.readAnchoredAtSeconds[MESSAGE] = (clockMillis / 1_000L).toULong()
            }
            val typed = controller.translationSource(MESSAGE, 1uL)
            parts =
                path.languages.mapValues { (part, language) ->
                    if (part == CAPTION) return@mapValues typed
                    typed.copy(text = "$language spoken", recording = storeTranscript(part, "$language spoken"))
                }
            otherSources = others.map { controller.translationSource(it.messageIdHex, 1uL) }
            test.backgroundScope.launch { session.observeReplyLanguage(controller) }
            test.backgroundScope.launch { session.observeRenditions(controller) }
            if (path.replyFirst) reply()
        }

        /** Finishes the transcript of the recording [part] with [text] and returns its attachment key. */
        fun storeTranscript(
            part: String,
            text: String,
        ): String {
            val cache = controller.appState.receivedVoiceTranscripts
            val account = controller.boundAccountRef.orEmpty()
            val key = "$MESSAGE#$part#1"
            VoiceTranscriptionScope(cache, account, automatic = false, controller.group.groupIdHex)
                .storeResult(key, AudioTranscriptUi(AudioTranscriptPhase.COMPLETE, text))
            return key
        }

        /** Selects the message as the reply. */
        fun reply() {
            controller.replyingTo = controller.timeline.first { it.record.messageIdHex == MESSAGE }.record
            settle()
        }

        /** Translate from the menu while [shown] is what the bubble shows of the message. */
        fun tap(vararg shown: String = parts.keys.toTypedArray()) {
            session.translateMessage(shown.map(parts::getValue))
            settle()
        }

        /** What the bubble's effect asks for under automatic translation. */
        fun translateAutomatically() {
            session.requestAutomatic(parts.values.toList())
            settle()
        }

        /** The button beside the bubble. */
        fun toggle() {
            session.toggle(parts.values.first { it in session.renditions })
            settle()
        }

        /** The bubble, or only the parts [gone], leaves the screen. */
        fun scrollAway(vararg gone: String = parts.keys.toTypedArray()) {
            gone.forEach { session.rowExited(parts.getValue(it)) }
            settle()
        }

        /** The bubble returns to the screen. */
        fun scrollBack() {
            parts.values.forEach(session::rowEntered)
            settle()
        }

        /** Other messages on screen take every free place. */
        fun fillTheScreen() {
            while (session.renditions.size < MAX_RENDITIONS) tapAnother()
        }

        /** The reader translates one more message that is on screen. */
        fun tapAnother() {
            session.translateMessage(listOf(otherSources[othersAsked++]))
            settle()
        }

        /** Every other message leaves the screen. */
        fun othersScrollAway() {
            otherSources.forEach(session::rowExited)
            settle()
        }

        /** Loads an older stretch of a longer history, which holds none of the rows here. */
        suspend fun pageAway() {
            scrollAway()
            load(List(3, ::olderRow), hasMoreAfter = true)
        }

        /** Loads the newest rows again. */
        suspend fun pageBack() {
            load(listOf(message) + others)
            scrollBack()
        }

        /** Loads the stretch that covers the message's place, without the message. */
        suspend fun loadWithoutIt() {
            load(listOf(olderRow(0)) + others, hasMoreBefore = true)
        }

        /** The row [index] of the stretch before the message. */
        private fun olderRow(index: Int) =
            timelineRecord(
                rowId(900 + index),
                timelineAt = 1uL + index.toULong(),
                plaintext = "$RECENT text",
            )

        /** The sender edits the caption. */
        suspend fun edit() {
            val edit = TimelineEditSummaryFfi(1uL, "e1".repeat(32), 3_000uL)
            val edited = message.copy(plaintext = "it text", edit = edit)
            change(TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.MESSAGE_EDITED_OR_REPROJECTED, edited))
        }

        /** The message is removed, and the screen acknowledges it. */
        suspend fun removeMessage() {
            change(TimelineMessageChangeFfi.Remove(MESSAGE, TimelineRemoveReasonFfi.INVALIDATED))
            session.retireRemovals(controller.pendingTimelineRemovedMessageIds, controller::acknowledgeTimelineRemovals)
            settle()
        }

        /** The disappearing message reaches its deadline, wherever its row is. */
        suspend fun passDeadline() {
            clockMillis = DEADLINE_SECONDS.toLong() * 1_000L
            controller.publishTimelineFromIndexes()
            settle()
            test.advanceTimeBy(FOREGROUND_SWEEP_MAX_DELAY_MS)
            settle()
        }

        /** The transcript of recording [index] is deleted from this device. */
        fun deleteTranscript(index: Int) {
            controller.appState.receivedVoiceTranscripts.forgetAttachment(
                controller.boundAccountRef.orEmpty(),
                controller.group.groupIdHex,
                setOf(MESSAGE),
                index,
            )
            settle()
        }

        /** What is left of the message after everything is delivered. */
        fun left(): Left {
            settle()
            assertTrue("${path.name}: over the limit", session.renditions.size <= MAX_RENDITIONS)
            val translated = parts.filterValues { it in session.renditions }
            val shown = translated.filterValues { session.renditions.getValue(it).showTranslation }
            val alone = session.suggestedTarget(MESSAGE, NOW_SECONDS)
            translateRecent()
            assertEquals("${path.name}: without a reply", RECENT, session.suggestedTarget(null, NOW_SECONDS))
            return Left(translated.keys, shown.keys, Suggested(alone, session.suggestedTarget(MESSAGE, NOW_SECONDS)))
        }

        /** The reader translates a message of today that is on screen, wherever the reply is. */
        private fun translateRecent() {
            val tracked = session.trackedSources.mapTo(hashSetOf(MESSAGE)) { it.messageId }
            val recentRow = controller.timeline.first { it.record.messageIdHex !in tracked }
            val recent = recentRow.record.messageIdHex
            session.translateMessage(listOf(controller.translationSource(recent, NOW_SECONDS)))
            settle()
        }

        /** Delivers one live [change] of the timeline. */
        private suspend fun change(change: TimelineMessageChangeFfi) {
            controller.testApplyLiveTimelineChanges(listOf(change))
            settle()
        }

        /** Replaces the loaded rows with one authoritative page. */
        private suspend fun load(
            rows: List<TimelineMessageRecordFfi>,
            hasMoreBefore: Boolean = false,
            hasMoreAfter: Boolean = false,
        ) {
            val page = TimelinePageFfi(rows, hasMoreBefore = hasMoreBefore, hasMoreAfter = hasMoreAfter)
            controller.applyTimelinePage(page, replaceWindow = true, updatePagination = true)
            settle()
        }

        /** Delivers snapshot changes to the observers and finishes the requests. */
        private fun settle() {
            Snapshot.sendApplyNotifications()
            test.runCurrent()
        }
    }

    private companion object {
        const val CAPTION = "caption"

        /** The language of all other messages. Only one recorded today counts for the chat's own suggestion. */
        const val RECENT = "es"

        /** Text in no language that the detector can name. */
        const val UNRECOGNIZED = "??"

        /** A language that Offline Translator reads but cannot translate into. */
        const val UNWRITABLE = "nn"
        const val OTHERS = MAX_RENDITIONS + 6
        const val DEADLINE_SECONDS = 10_600uL
        const val NOW_SECONDS = 100_000_000uL
        val MESSAGE = "a".repeat(64)

        /** A stable message id for the other row [index]. */
        fun rowId(index: Int): String = index.toString(16).padStart(64, '0')
    }
}
