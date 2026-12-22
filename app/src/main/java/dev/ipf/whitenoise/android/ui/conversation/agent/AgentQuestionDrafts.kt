package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.core.agent.AgentItem
import dev.ipf.whitenoise.android.core.agent.AgentItemBody
import dev.ipf.whitenoise.android.state.ConversationController

/**
 * The ordinary part of one question card's unfinished answer: typed text and ticked options by question id. A secret
 * question's answer stays with the card that shows it and never comes here.
 */
@Stable
internal class AgentQuestionDraft {
    private val fields = HashMap<String, TextFieldState>()
    private var newestVersion = Long.MIN_VALUE

    /** Set once the message, chat or account is gone, so a card that was about to show the answer cannot keep it. */
    var forgotten = false

    /** Ticked options of the ordinary questions. */
    val selections = QuestionSelectionState()

    /** Characters typed over all questions. */
    val length: Int get() = fields.values.sumOf { it.text.length }

    val isEmpty: Boolean get() = length == 0 && selections.selected.isEmpty()

    /** The text field of the question named [id], empty the first time it is asked for. */
    fun field(id: String): TextFieldState = fields.getOrPut(id) { TextFieldState() }

    /**
     * Whether [version] of the question is the newest seen so far. The transcript and the activity sheet load rows
     * separately, and the one that lags must not drop an answer to the newer version.
     */
    fun isNewest(version: Long): Boolean {
        newestVersion = maxOf(newestVersion, version)
        return version == newestVersion
    }

    /**
     * Drops whatever no longer fits [question]: withdrawn questions and options, and questions turned secret. Does
     * nothing when a newer [version] was seen.
     */
    fun reconcile(
        question: AgentItemBody.Question,
        version: Long,
    ) {
        if (!isNewest(version)) return
        val ordinary = question.questions.filterNot { it.secret }
        fields.keys.retainAll(ordinary.mapTo(HashSet()) { it.id })
        selections.reconcile(ordinary)
    }

    /** Empties the answer in place, so a card that is still on screen starts over. */
    fun clear() {
        fields.values.forEach { it.clearText() }
        forgetUndo()
        selections.clear()
    }

    /** Drops the fields' undo history, which can hold far more text than the fields themselves. */
    @OptIn(ExperimentalFoundationApi::class)
    fun forgetUndo() {
        fields.values.forEach { it.undoState.clearHistory() }
    }
}

/** The question one unfinished answer belongs to. */
internal data class AgentQuestionKey(
    val accountRef: String,
    val groupIdHex: String,
    val rowId: String,
)

/**
 * Unfinished ordinary answers for as long as the process lives, so scrolling, leaving the chat, App Lock and Activity
 * recreation keep them. Memory only: nothing here reaches Android's saved state or disk. Answers no card shows are
 * bounded by [maxDrafts] and [maxCharacters], and the one unseen for longest goes first.
 */
internal class AgentQuestionDrafts(
    private val maxDrafts: Int = MAX_UNSEEN_DRAFTS,
    private val maxCharacters: Int = MAX_UNSEEN_CHARACTERS,
) {
    private class Entry(
        val draft: AgentQuestionDraft,
    ) {
        // The transcript and the activity sheet can show the same question at once.
        var cards = 0
    }

    private val lock = Any()

    // Oldest first: an entry moves to the end when its last card goes away.
    private val entries = LinkedHashMap<AgentQuestionKey, Entry>()

    /** The answer kept for [key], or a new empty one. Every card for the question shares it. */
    fun draftFor(key: AgentQuestionKey): AgentQuestionDraft =
        synchronized(lock) {
            entries.getOrPut(key) { Entry(AgentQuestionDraft()) }.draft
        }

    /** Keeps [draft] while a card shows it. The returned call releases it and drops it if nothing was entered. */
    fun show(
        key: AgentQuestionKey,
        draft: AgentQuestionDraft,
    ): () -> Unit {
        val entry =
            synchronized(lock) {
                if (draft.forgotten) return {}
                entries.getOrPut(key) { Entry(draft) }.also { it.cards++ }
            }
        return { synchronized(lock) { release(key, entry) } }
    }

    /** Applies [change] to each of this chat's answers, including one a card still shows. */
    fun update(
        accountRef: String,
        groupIdHex: String,
        change: (rowId: String, draft: AgentQuestionDraft) -> Unit,
    ) {
        val kept =
            synchronized(lock) {
                entries.filterKeys { it.accountRef == accountRef && it.groupIdHex == groupIdHex }
            }
        kept.forEach { (key, entry) -> change(key.rowId, entry.draft) }
        synchronized(lock) { trim() }
    }

    /** Forgets the answer to a question whose message was removed. */
    fun forgetQuestion(
        accountRef: String,
        groupIdHex: String,
        rowId: String,
    ) = forget { it == AgentQuestionKey(accountRef, groupIdHex, rowId) }

    /** Forgets every answer of a signed-out or wiped account. */
    fun forgetAccount(accountRef: String) = forget { it.accountRef == accountRef }

    /** Forgets every answer in a chat removed from this device. */
    fun forgetGroup(
        accountRef: String,
        groupIdHex: String,
    ) = forget { it.accountRef == accountRef && it.groupIdHex == groupIdHex }

    /** Removes every answer whose question [matches]. */
    private fun forget(matches: (AgentQuestionKey) -> Boolean) {
        synchronized(lock) {
            entries.filterKeys(matches).forEach { (key, entry) ->
                entry.draft.forgotten = true
                entries.remove(key)
            }
        }
    }

    /** Counts one card out. The last one makes the answer the newest, or drops it when empty. */
    private fun release(
        key: AgentQuestionKey,
        entry: Entry,
    ) {
        entry.cards--
        // An answer forgotten while its card was up must not come back.
        if (entry.cards > 0 || entries[key] !== entry) return
        entry.draft.forgetUndo()
        entries.remove(key)
        entries[key] = entry
        trim()
    }

    /** Drops empty answers no card shows, then the oldest ones until the rest fit both limits. */
    private fun trim() {
        entries.values.removeAll { it.cards == 0 && it.draft.isEmpty }
        val unseen = entries.filterValues { it.cards == 0 }
        var count = unseen.size
        var characters = unseen.values.sumOf { it.draft.length }
        for ((key, entry) in unseen) {
            if (count <= maxDrafts && characters <= maxCharacters) break
            entries.remove(key)
            count--
            characters -= entry.draft.length
        }
    }
}

private const val MAX_UNSEEN_DRAFTS = 32
private const val MAX_UNSEEN_CHARACTERS = 262_144

/** The kept answer for [item] when it draws a question card in [controller]'s chat, otherwise null. */
@Composable
internal fun rememberQuestionDraft(
    item: AgentItem,
    controller: ConversationController,
): AgentQuestionDraft? {
    val account = controller.conversationAccountRef
    if (account == null || agentItemLayout(item) != AgentItemLayout.QuestionCard) return null
    val drafts = controller.appState.retainedConversationStates.questionDrafts
    val key = AgentQuestionKey(account, controller.group.groupIdHex, item.rowId)
    val draft = remember(drafts, key) { drafts.draftFor(key) }
    DisposableEffect(drafts, key, draft) {
        val hide = drafts.show(key, draft)
        onDispose { hide() }
    }
    return draft
}

/**
 * Keeps unfinished answers in step with their loaded questions, also while a card is out of view: drops what a new
 * version no longer asks, and clears the answer once its question was answered, withdrawn or deleted. The agent closes
 * a question once it accepts an answer, so this is where a sent answer goes too: until then a delivery failure, a
 * refusal or a missing reply leaves it on the card to send again.
 */
@Composable
internal fun ReconcileQuestionDrafts(
    controller: ConversationController,
    account: String,
    rows: List<TimelineMessageRecordFfi>,
) {
    val drafts = controller.appState.retainedConversationStates.questionDrafts
    val group = controller.group.groupIdHex
    val deleted = controller.deletedMessageIds
    LaunchedEffect(drafts, account, group, rows, deleted) {
        drafts.update(account, group) { rowId, draft ->
            val row = rows.firstOrNull { it.messageIdHex == rowId }
            val item = row?.agentItem
            val question = row?.let(controller.agentTimeline::itemFor)?.body as? AgentItemBody.Question
            when {
                rowId in deleted || row?.isGone() == true -> draft.clear()
                item == null || !draft.isNewest(item.version.toLong()) -> Unit
                item.state !in OPEN_AGENT_STATES -> draft.clear()
                question != null -> draft.reconcile(question, item.version.toLong())
            }
        }
    }
}

/** Whether this question's message was removed, which no later version undoes. */
private fun TimelineMessageRecordFfi.isGone(): Boolean = deleted || invalidationStatus != null
