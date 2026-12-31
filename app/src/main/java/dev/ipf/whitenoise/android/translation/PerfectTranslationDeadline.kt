package dev.ipf.whitenoise.android.translation

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** One Perfect request budget, shared by every queue and provider call inside it. */
internal class PerfectTranslationDeadline(
    clock: TimeSource = TimeSource.Monotonic,
) : AbstractCoroutineContextElement(Key) {
    private val expires = clock.markNow() + TranslationProvider.PERFECT_OFFLINE_TRANSLATOR.requestTimeoutMs.milliseconds
    internal var queued = false

    suspend fun <T : Any> within(translate: suspend () -> T): T =
        withTimeoutOrNull(-expires.elapsedNow()) { withContext(this@PerfectTranslationDeadline) { translate() } }
            ?: throw TranslationException(
                if (queued) TranslationFailure.REQUEST_DEADLINE else TranslationFailure.TIMEOUT,
            )

    companion object Key : CoroutineContext.Key<PerfectTranslationDeadline>
}

/** Mark waiting before suspension so an exhausted queue budget is reported as a per-message failure. */
internal suspend fun <T> Semaphore.withTranslationPermit(work: suspend () -> T): T {
    if (!tryAcquire()) {
        currentCoroutineContext()[PerfectTranslationDeadline]?.queued = true
        acquire()
    }
    try {
        return work()
    } finally {
        release()
    }
}
