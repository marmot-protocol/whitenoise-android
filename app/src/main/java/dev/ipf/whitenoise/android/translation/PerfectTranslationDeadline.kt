package dev.ipf.whitenoise.android.translation

import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** One Perfect request budget, shared by every queue and provider call inside it. */
internal class PerfectTranslationDeadline(
    private val clock: TimeSource = TimeSource.Monotonic,
) : AbstractCoroutineContextElement(Key) {
    private val expires = clock.markNow() + TranslationProvider.PERFECT_OFFLINE_TRANSLATOR.requestTimeoutMs.milliseconds
    private var providerTimedOut = false

    suspend fun <T : Any> within(translate: suspend () -> T): T =
        withTimeoutOrNull(-expires.elapsedNow()) { withContext(this@PerfectTranslationDeadline) { translate() } }
            ?: throw TranslationException(
                if (providerTimedOut) TranslationFailure.TIMEOUT else TranslationFailure.REQUEST_DEADLINE,
            )

    /** Only classify an expired request as a provider failure after one call has had its full inference budget. */
    suspend fun <T> whileProviderOwnsSlot(call: suspend () -> T): T {
        val started = clock.markNow()
        try {
            return call()
        } finally {
            providerTimedOut =
                expires.hasPassedNow() &&
                started.elapsedNow() >= PERFECT_INFERENCE_TIMEOUT_MS.milliseconds
        }
    }

    companion object Key : CoroutineContext.Key<PerfectTranslationDeadline>
}

private const val PERFECT_INFERENCE_TIMEOUT_MS = 120_000L
