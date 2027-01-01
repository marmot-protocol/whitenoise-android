package dev.ipf.whitenoise.android.translation

import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** One Perfect request budget, shared by every queue and provider call inside it. */
internal class PerfectTranslationDeadline(
    private val clock: TimeSource = TimeSource.Monotonic,
) : AbstractCoroutineContextElement(Key) {
    private val expires = clock.markNow() + TranslationProvider.PERFECT_OFFLINE_TRANSLATOR.requestTimeoutMs.milliseconds

    @Volatile private var submittedAt: TimeMark? = null

    private var providerTimedOut = false

    suspend fun <T : Any> within(translate: suspend () -> T): T =
        withTimeoutOrNull(-expires.elapsedNow()) { withContext(this@PerfectTranslationDeadline) { translate() } }
            ?: throw TranslationException(
                if (providerTimedOut) TranslationFailure.TIMEOUT else TranslationFailure.REQUEST_DEADLINE,
            )

    /** A submitted call gets its full inference budget, while a stalled connection counts from slot admission. */
    suspend fun <T> whileProviderOwnsSlot(call: suspend () -> T): T {
        val slotAcquiredAt = clock.markNow()
        submittedAt = null
        try {
            return call()
        } finally {
            val providerTime = (submittedAt ?: slotAcquiredAt).elapsedNow()
            providerTimedOut =
                expires.hasPassedNow() &&
                providerTime >= PERFECT_INFERENCE_TIMEOUT_MS.milliseconds
        }
    }

    /** Called on the Binder worker immediately before submitting text. */
    fun noteSubmission() {
        submittedAt = clock.markNow()
    }

    companion object Key : CoroutineContext.Key<PerfectTranslationDeadline>
}

private const val PERFECT_INFERENCE_TIMEOUT_MS = 120_000L
