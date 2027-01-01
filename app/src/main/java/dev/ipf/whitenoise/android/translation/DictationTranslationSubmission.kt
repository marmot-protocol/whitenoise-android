package dev.ipf.whitenoise.android.translation

import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Dictation keeps its original words when its permission lapses while an IPC waits. */
internal suspend fun translateWhileDictationOriginCurrent(
    originCurrent: () -> Boolean,
    translate: suspend () -> String?,
): String? =
    try {
        withContext(DictationTranslationOrigin(originCurrent)) {
            if (originCurrent()) translate() else null
        }
    } catch (_: DictationTranslationOriginLost) {
        null
    }

/** Captured on the request coroutine and checked on the Binder worker at text submission. */
internal class DictationTranslationOrigin(
    private val current: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    /** Refuse text submission if the original dictation can no longer use this binding. */
    fun checkCurrent() {
        if (!current()) throw DictationTranslationOriginLost()
    }

    companion object Key : CoroutineContext.Key<DictationTranslationOrigin>
}

private class DictationTranslationOriginLost : Exception()
