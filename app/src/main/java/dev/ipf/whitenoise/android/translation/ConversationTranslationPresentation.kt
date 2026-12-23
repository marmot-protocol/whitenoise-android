package dev.ipf.whitenoise.android.translation

/** Restore the visible row's eligibility to contribute a composer language suggestion. */
internal fun ConversationTranslationSession.rowEntered(source: TranslationSource) {
    renditions[source]?.takeUnless { it.rowComposed }?.let {
        renditions[source] = it.copy(rowComposed = true)
    }
}

/** Switch this row between its retained translation and the original text. */
internal fun ConversationTranslationSession.toggle(source: TranslationSource) {
    renditions[source]?.let { renditions[source] = it.copy(showTranslation = !it.showTranslation) }
}
