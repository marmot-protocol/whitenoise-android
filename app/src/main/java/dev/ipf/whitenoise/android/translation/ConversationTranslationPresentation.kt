package dev.ipf.whitenoise.android.translation

/** Restore the visible row's eligibility to contribute a composer language suggestion. */
internal fun ConversationTranslationSession.rowEntered(source: TranslationSource) {
    renditions[source]?.takeUnless { it.rowComposed }?.let {
        renditions[source] = it.copy(rowComposed = true)
    }
}

/** Switch every translated part of this row's message between its retained translation and the original text. */
internal fun ConversationTranslationSession.toggle(source: TranslationSource) {
    renditions[source]?.let { showTranslations(source, !it.showTranslation) }
}

/** Lets every finished part of the message of [source] show its translation, or its original when [shown] is false. */
internal fun ConversationTranslationSession.showTranslations(
    source: TranslationSource,
    shown: Boolean,
) {
    translatedParts(source).forEach { part ->
        renditions[part]?.takeIf { it.showTranslation != shown }?.let {
            renditions[part] = it.copy(showTranslation = shown)
        }
    }
}

/** The menu's Translate for every part of one message, so a caption and its transcripts change language together. */
internal fun ConversationTranslationSession.translateMessage(sources: List<TranslationSource>) {
    sources.forEach { translateMessage(it) }
}

/** Whether the message of [source] shows its translations. One button switches them all, so its parts agree. */
internal fun ConversationTranslationSession.messageShowsTranslation(source: TranslationSource): Boolean =
    translatedParts(source).none { renditions[it]?.showTranslation == false }

/** The finished parts of the same message, revision and target, including a transcript that is hidden for now. */
internal fun ConversationTranslationSession.translatedParts(source: TranslationSource): List<TranslationSource> =
    renditions.keys.filter {
        it.messageId == source.messageId && it.revision == source.revision && it.target == source.target
    }

/** The translation that replaces the typed text among [sources], or null while the original is shown. */
internal fun ConversationTranslationSession.shownBodyTranslation(sources: List<TranslationSource>): String? =
    sources.firstOrNull { it.recording == null }?.let(::shownTranslation)

/** The translations shown instead of finished transcripts among a message's [parts], by attachment key. */
internal fun ConversationTranslationSession.translatedTranscripts(parts: List<TranslationSource>): Map<String, String> {
    if (parts.none { it.recording != null }) return emptyMap()
    return buildMap {
        parts.forEach { part ->
            val recording = part.recording ?: return@forEach
            shownTranslation(part)?.let { put(recording, it) }
        }
    }
}

/** This part's translation while its message shows it. */
private fun ConversationTranslationSession.shownTranslation(source: TranslationSource): String? {
    val rendition = renditions[source] ?: return null
    return rendition.text.takeIf { rendition.showTranslation }
}
