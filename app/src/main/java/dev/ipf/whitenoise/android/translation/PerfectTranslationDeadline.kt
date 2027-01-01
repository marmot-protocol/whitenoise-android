package dev.ipf.whitenoise.android.translation

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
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

    private var submission: CompletableDeferred<TimeMark>? = null

    private var providerTimedOut = false

    suspend fun <T : Any> within(translate: suspend () -> T): T =
        withTimeoutOrNull(-expires.elapsedNow()) { withContext(this@PerfectTranslationDeadline) { translate() } }
            ?: throw TranslationException(
                if (providerTimedOut) TranslationFailure.TIMEOUT else TranslationFailure.REQUEST_DEADLINE,
            )

    /** A submitted call gets 120 seconds from submission. A stalled bind is classified at the shared deadline. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun <T : Any> whileProviderOwnsSlot(call: suspend () -> T): T {
        val slotAcquiredAt = clock.markNow()
        val submittedAt = CompletableDeferred<TimeMark>()
        submission = submittedAt
        try {
            return coroutineScope {
                val response = async { call() }
                try {
                    select {
                        response.onAwait { it }
                        submittedAt.onAwait { submitted ->
                            val inferenceEnds = submitted + PERFECT_INFERENCE_TIMEOUT_MS.milliseconds
                            withTimeoutOrNull(-inferenceEnds.elapsedNow()) { response.await() }
                                ?: throw TranslationException(TranslationFailure.TIMEOUT)
                        }
                    }
                } finally {
                    response.cancel()
                }
            }
        } finally {
            val providerStartedAt = if (submittedAt.isCompleted) submittedAt.getCompleted() else slotAcquiredAt
            providerTimedOut =
                expires.hasPassedNow() &&
                providerStartedAt.elapsedNow() >= PERFECT_INFERENCE_TIMEOUT_MS.milliseconds
            submission = null
        }
    }

    /** Captures this slot so its Binder worker can start the inference clock as it submits text. */
    fun submissionObserver(): () -> Unit {
        val submittedAt = submission
        return { submittedAt?.complete(clock.markNow()) }
    }

    companion object Key : CoroutineContext.Key<PerfectTranslationDeadline>
}

private const val PERFECT_INFERENCE_TIMEOUT_MS = 120_000L
