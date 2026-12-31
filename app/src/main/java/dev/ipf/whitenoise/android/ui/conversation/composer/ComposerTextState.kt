package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.state.AgentAnswerWrites
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationUnsavedEdits
import dev.ipf.whitenoise.android.state.MessageRevisionEditor
import dev.ipf.whitenoise.android.state.agentAnswerWrites
import dev.ipf.whitenoise.android.state.captureAnswerDraft

/**
 * Hoisted composer text state (#1206). Sharing one instance across the main
 * composer and the long-message reader's composer keeps their in-progress text
 * and edit-restore state from drifting — both `ComposerBar`s delegate their
 * `textFieldValue`/`preEditFieldValue` to the same backing [MutableState]. An
 * explicit external revision can rehydrate that state after another entry
 * point, such as Android system share, updates the persisted draft.
 */
@Stable
internal class ComposerTextState(
    initial: TextFieldValue,
    internal val answerWrites: AgentAnswerWrites = AgentAnswerWrites(),
    internal val captureAnswerDraft: (String) -> () -> Boolean = { { true } },
    internal val unsavedEdits: ConversationUnsavedEdits = ConversationUnsavedEdits(),
) : MessageRevisionEditor {
    private var contentRevision = 0L
    override val contentGeneration: Long get() = contentRevision

    /** Keep both composer surfaces in step with dictation while a tapped option is being addressed. */
    internal val agentAnswerPending: Boolean get() = answerWrites.inProgress

    /** Direct edits from either composer surface; selection/composition and external restoration do not advance it. */
    var userTextEditRevision by mutableStateOf(0L)
        private set
    val valueState: MutableState<TextFieldValue> = mutableStateOf(initial)
    override val currentValue: TextFieldValue get() = valueState.value
    val preEditState: MutableState<TextFieldValue?> = mutableStateOf(null)

    override var editOwnerId by mutableStateOf<String?>(null)
        private set
    var focusRequestedForEdit = false

    /**
     * The tap and the composition fallback can both enter. Never overwrite typing between them. A revision typed
     * before the lock or a recreated Activity took the composer away continues instead of [text].
     */
    fun beginEdit(
        id: String,
        text: String,
    ) {
        if (editOwnerId == id) return
        if (preEditState.value == null) preEditState.value = valueState.value
        val revision = unsavedEdits.continueMessageRevision(id, this, text)
        updateValue(revision ?: TextFieldValue(text, TextRange(text.length)))
        editOwnerId = id
        focusRequestedForEdit = false
    }

    /** Keep a removed target's typed revision through the exit effect. Normal cancellation restores the old draft. */
    override fun finishEdit(keepRevision: Boolean) {
        editOwnerId = null
        if (!keepRevision) preEditState.value?.let(::updateValue)
        preEditState.value = null
        focusRequestedForEdit = false
    }

    /**
     * True from the moment an accepted send empties the field until the pill has applied that
     * collapse, or until the next content edit. Non-flight sends snap in the acceptance frame. Only
     * an actually admitted flight shares its clock with the pill. A later dismiss/refocus tweens again.
     */
    var collapsedBySend by mutableStateOf(false)
        private set

    private var collapseFlight: dev.ipf.whitenoise.android.ui.conversation.ComposerSendFlight? = null
    private var animatedSendCollapse by mutableStateOf(false)

    /** Associates geometry animation only with this cleared input generation and its admitted flight. */
    fun animateAcceptedCollapse(flight: dev.ipf.whitenoise.android.ui.conversation.ComposerSendFlight?) {
        collapseFlight = flight?.takeIf { collapsedBySend && it.inputGeneration == contentRevision }
        animatedSendCollapse = collapseFlight != null
    }

    /** An expired/missing destination or retired owner must snap the remaining geometry at any nonzero scale. */
    fun animatesAcceptedCollapse(flight: dev.ipf.whitenoise.android.ui.conversation.ComposerSendFlight?): Boolean {
        if (!animatedSendCollapse || flight !== collapseFlight) return false
        return flight?.inputGeneration == contentRevision
    }

    /** Called by the pill once the send collapse has been applied, so later geometry tweens again. */
    fun consumeSendCollapse() {
        collapsedBySend = false
        animatedSendCollapse = false
        collapseFlight = null
    }

    /** Captures the exact content generation an asynchronous acceptance may clear. */
    fun acceptanceToken(): ComposerAcceptanceToken =
        ComposerAcceptanceToken(
            text = valueState.value.text,
            source = this,
            contentRevision = contentRevision,
            translationEdit = unsavedEdits.translation,
            translationRevision = unsavedEdits.translations.revision,
        )

    /**
     * Retains exact editor ownership until durable acceptance, including a failed bubble's later Retry. The sent
     * caption may be a translation of the editor text, so ownership follows the editor content, not the caption.
     */
    fun captureCaptionSettlement(): () -> Unit {
        val token = acceptanceToken()
        return { clearAccepted(token) }
    }

    /** Same as [captureCaptionSettlement], returning whether this send still owned and cleared the caption. */
    fun captureCaptionSettlementOwnership(): () -> Boolean {
        val token = acceptanceToken()
        return { clearAccepted(token) }
    }

    /** Applies field state while advancing acceptance ownership only for content edits. */
    override fun updateValue(value: TextFieldValue) {
        if (value.text != valueState.value.text) {
            contentRevision += 1L
            collapsedBySend = false
            animatedSendCollapse = false
            collapseFlight = null
        }
        valueState.value = value
        editOwnerId?.let { unsavedEdits.keepMessageRevision(it, this, value) }
    }

    /** Applies an editor-originated value, preserving a shared explicit intent signal across both composer surfaces. */
    fun updateValueFromUser(value: TextFieldValue): Boolean {
        val textChanged = value.text != valueState.value.text
        updateValue(value)
        if (textChanged) userTextEditRevision += 1L
        // Without this the recomposer hears of the write only after some unrelated one, and an insert built on the
        // still-composed value drops this edit.
        Snapshot.sendApplyNotifications()
        return textChanged
    }

    /** Clears an accepted send only while its exact text and translation generation still owns the field. */
    fun clearAccepted(token: ComposerAcceptanceToken): Boolean {
        val translationRevision = unsavedEdits.translations.revision
        if (!token.isCurrentFor(this, valueState.value.text, contentRevision, translationRevision)) return false
        updateValue(TextFieldValue(""))
        unsavedEdits.translations.accept(token.translationEdit, from = this)
        animatedSendCollapse = false
        collapseFlight = null
        collapsedBySend = true
        return true
    }
}

/** Remembers one [ComposerTextState] per [draftKey], recreated from [initialDraft] when [externalRevision] changes. */
@Composable
internal fun rememberComposerTextState(
    draftKey: Any?,
    initialDraft: TextFieldValue = TextFieldValue(""),
    externalRevision: Any? = 0,
): ComposerTextState = remember(draftKey, externalRevision) { ComposerTextState(initialDraft) }

/**
 * Bind option taps to the mounted owner, including draft writes that arrive before recomposition. A draft that returns
 * after a refused send, or in a reopened chat, brings its edited translation with it.
 */
@Composable
internal fun ConversationController.rememberConversationComposerTextState(
    initialDraft: TextFieldValue,
    externalRevision: Any?,
): ComposerTextState {
    val account = boundAccountRef
    val groupId = group.groupIdHex
    return remember(this, composerDraftOwnerKey(account, groupId), externalRevision) {
        ComposerTextState(initialDraft, agentAnswerWrites(), ::captureAnswerDraft, unsavedEdits)
            .also { unsavedEdits.translations.open(it, initialDraft.text) }
    }
}

/**
 * Restore the draft on the Cancel tap so the first frame without the Edit pill already shows it.
 * An outgoing pill cannot cancel a different message that has taken over the editor.
 */
internal fun ComposerTextState.cancelEdit(
    id: String,
    onCancelEdit: () -> Unit,
) {
    if (editOwnerId != id) return
    finishEdit()
    onCancelEdit()
}
