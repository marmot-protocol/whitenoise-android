package dev.ipf.whitenoise.android.translation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Dictation keeps its original words when its permission lapses while an IPC waits. */
internal suspend fun translateWhileDictationOriginCurrent(
    originCurrent: () -> Boolean,
    lockAllowsSubmission: () -> Boolean,
    translate: suspend () -> String?,
): String? =
    try {
        withContext(DictationTranslationOrigin(originCurrent, lockAllowsSubmission)) {
            if (originCurrent()) translate() else null
        }
    } catch (_: DictationTranslationOriginLost) {
        null
    }

/** Captured on the request coroutine and checked on Main just before the Binder worker submits text. */
internal class DictationTranslationOrigin(
    private val current: () -> Boolean,
    private val lockAllowsSubmission: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    /** The worker waits under the request deadline while Main reads the current composer and timeline. */
    fun checkCurrent() {
        runBlocking(Dispatchers.Main.immediate) {
            if (!current()) throw DictationTranslationOriginLost()
        }
    }

    /** Recheck App Lock on the worker after the last operation that can wait. */
    fun checkLockBeforeSubmission() {
        if (!lockAllowsSubmission()) throw DictationTranslationOriginLost()
    }

    companion object Key : CoroutineContext.Key<DictationTranslationOrigin>
}

private class DictationTranslationOriginLost : Exception()
