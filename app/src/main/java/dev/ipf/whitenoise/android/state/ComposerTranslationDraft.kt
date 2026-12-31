package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.translation.ComposerTranslationEdit
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * The outgoing translation a person changed by hand in one chat, the second half of that chat's unsent draft. An
 * accepted send sets its edit aside until MDK owns the message, so a draft that comes back brings its edit back too.
 */
internal class ComposerTranslationDraft {
    /** The edited translation, or null while Send uses the engine's own text. */
    var edit by mutableStateOf<ComposerTranslationEdit?>(null)

    /** Advances with every change the person makes, so an earlier send leaves the changed translation alone. */
    var revision = 0L
        private set

    /** The edit an accepted send took out of the composer before that send was settled. */
    private var sent by mutableStateOf<ComposerTranslationEdit?>(null)

    /** True from a refusal until a composer opens with the draft that came back, which an open message edit delays. */
    private var awaitsComposer = false

    /** The composer that shows this draft now, held weakly. One it replaced can still settle a send. */
    private var composer by mutableStateOf<WeakReference<Any>?>(null)

    /** Records [changed] as the person's own change. */
    fun change(changed: ComposerTranslationEdit?) {
        edit = changed
        awaitsComposer = false
        revision += 1L
    }

    /**
     * Records whether the person has Translate on. That also holds for the edit of a message still being sent, so one
     * that is refused comes back set aside when Translate was turned off meanwhile.
     */
    fun setOpen(open: Boolean) {
        edit = edit?.copy(open = open)
        sent = sent?.copy(open = open)
    }

    /** Makes [opened] the composer of this draft. When it opens with the [original] of a sent edit, both return. */
    fun open(
        opened: Any,
        original: String,
    ) {
        composer = WeakReference(opened)
        awaitsComposer = false
        val returning = returningWith(original) ?: return
        edit = returning.copy(source = original)
        sent = null
    }

    /**
     * Forgets an edit whose Translate is off once the composer shows other text than its original. A field that the
     * refused message emptied and that does not have its draft back yet says nothing about that draft.
     */
    fun dropSetAsideUnless(shown: String) {
        if (awaitsComposer && shown.isBlank()) return
        if (edit?.let { !it.open && it.source != shown } == true) edit = null
    }

    /** Whether an edit is on with the draft [original], or returns with it once a composer opens. */
    fun waitsWith(original: String): Boolean = (edit ?: returningWith(original))?.open == true

    /** The sent edit that comes back when its [original] is in the draft again. */
    private fun returningWith(original: String): ComposerTranslationEdit? {
        val returns = edit == null && original.isNotBlank()
        return sent?.takeIf { returns && it.belongsTo(original) }
    }

    /**
     * Takes [delivered] out of the composer [from] that sent it, unless the person or another composer moved on.
     * Turning Translate off while the send was prepared keeps the same edit, which a refusal then returns set aside.
     */
    fun accept(
        delivered: ComposerTranslationEdit?,
        from: Any,
    ) {
        val current = composer?.let { it.get() === from } != false
        val taken = edit?.takeIf { current && delivered?.isSameAs(it) == true } ?: return
        edit = null
        sent = taken
    }

    /**
     * Returns [refused] with its [original] as that goes back into the draft, unless the person already made another
     * edit. It does not wait for a composer, because dictated words can join the original before one opens. An edit
     * set aside for other text than [original] keeps its own source, so it never passes for a current translation.
     */
    fun refuse(
        refused: ComposerTranslationEdit?,
        original: String,
    ) {
        val returning = sent?.takeIf { refused?.isSameAs(it) == true } ?: return
        if (edit == null) {
            edit = if (returning.belongsTo(original)) returning.copy(source = original) else returning
            awaitsComposer = true
        }
        sent = null
    }

    /** Forgets [delivered] once MDK owns its message. The open draft lost it too only when [clearsDraft]. */
    fun settle(
        delivered: ComposerTranslationEdit?,
        clearsDraft: Boolean,
    ) {
        if (delivered == null) return
        if (sent?.isSameAs(delivered) == true) sent = null
        if (clearsDraft && edit?.isSameAs(delivered) == true) edit = null
    }

    /** Forgets everything typed here. */
    fun clear() {
        edit = null
        sent = null
    }
}

/** Every chat's [ComposerTranslationDraft], in memory only, so closing a chat keeps what was typed in it. */
internal class ComposerTranslationDrafts {
    private val drafts = ConcurrentHashMap<Pair<String, String>, ComposerTranslationDraft>()

    /** The one draft of [accountRef]'s chat [groupIdHex]. */
    fun of(
        accountRef: String,
        groupIdHex: String,
    ): ComposerTranslationDraft = drafts.getOrPut(accountRef to groupIdHex, ::ComposerTranslationDraft)

    /** Forgets what was typed in the chat [groupIdHex] of [accountRef], which a removal that fails can leave open. */
    fun clear(
        accountRef: String,
        groupIdHex: String,
    ) {
        drafts[accountRef to groupIdHex]?.clear()
    }

    /** Forgets every chat of [accountRef]. */
    fun removeAccount(accountRef: String) {
        drafts.keys.filter { it.first == accountRef }.forEach { drafts.remove(it)?.clear() }
    }
}

/** Whether this edit was made for [original], which a stored draft may return without the white space at its ends. */
private fun ComposerTranslationEdit.belongsTo(original: String): Boolean = source.trim() == original.trim()

/** Whether [other] is this edit, also after its draft was stored and read back. */
private fun ComposerTranslationEdit.isSameAs(other: ComposerTranslationEdit): Boolean {
    val sameWords = text == other.text && target == other.target
    return sameWords && retryFailure == other.retryFailure && belongsTo(other.source)
}
