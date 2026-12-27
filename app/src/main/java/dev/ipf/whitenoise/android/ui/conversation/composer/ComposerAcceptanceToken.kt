package dev.ipf.whitenoise.android.ui.conversation.composer

import dev.ipf.whitenoise.android.translation.ComposerTranslationEdit

/** Opaque content generation and source-state identity captured before an asynchronous send. */
internal class ComposerAcceptanceToken(
    val text: String,
    private val source: ComposerTextState,
    private val contentRevision: Long,
    /** The edited translation this send delivers in place of [text], if any. */
    val translationEdit: ComposerTranslationEdit? = null,
    private val translationRevision: Long = 0L,
) {
    /**
     * Rejects callbacks transported into a replacement state even when text and revision alias, and a translation the
     * person changed since, which still needs its original.
     */
    fun isCurrentFor(
        state: ComposerTextState,
        text: String,
        contentRevision: Long,
        translationRevision: Long,
    ): Boolean =
        source === state &&
            this.text == text &&
            this.contentRevision == contentRevision &&
            this.translationRevision == translationRevision
}
