package dev.ipf.whitenoise.android.translation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Dictation keeps its original words when its permission lapses while an IPC waits. */
internal suspend fun translateWhileDictationOriginCurrent(
    originCurrent: () -> Boolean,
    lockAllowsSubmission: () -> Boolean,
    awaitLockAdmission: suspend () -> Boolean = { true },
    translate: suspend () -> String?,
): String? =
    try {
        withContext(DictationTranslationOrigin(originCurrent, lockAllowsSubmission, awaitLockAdmission)) {
            if (originCurrent()) translate() else null
        }
    } catch (_: DictationTranslationOriginLost) {
        null
    }

/** Captured on the request coroutine and checked on Main just before the Binder worker submits text. */
internal class DictationTranslationOrigin(
    private val current: () -> Boolean,
    private val lockAllowsSubmission: () -> Boolean,
    private val awaitLockAdmission: suspend () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    /** Waits for the captured App Lock probe and rechecks the full origin on the caller's Main coroutine. */
    suspend fun awaitCurrent(): Boolean = awaitLockAdmission() && current()

    /** A pending App Lock probe may finish before submission, under the cancellation and deadline of this request. */
    fun checkCurrent(request: CoroutineContext) {
        val admitted = runBlocking(Dispatchers.Main.immediate + request.job) { awaitCurrent() }
        if (!admitted) throw DictationTranslationOriginLost()
    }

    /** Recheck App Lock on the worker after the last operation that can wait. */
    fun checkLockBeforeSubmission() {
        if (!lockAllowsSubmission()) throw DictationTranslationOriginLost()
    }

    companion object Key : CoroutineContext.Key<DictationTranslationOrigin>
}

private class DictationTranslationOriginLost : Exception()
