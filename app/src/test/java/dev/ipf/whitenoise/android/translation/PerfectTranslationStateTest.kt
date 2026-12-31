package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class PerfectTranslationStateTest {
    /** A rejection for one message leaves later automatic work eligible. */
    @Test
    fun aLongMessageOrBusyProviderDoesNotBlockLaterAutomaticTranslation() =
        runTest {
            for (cause in listOf(TranslationFailure.INPUT_TOO_LONG, TranslationFailure.ENGINE_BUSY)) {
                val requests = mutableListOf<String>()
                val session =
                    translationTestSession(backgroundScope) { text ->
                        requests += text
                        if (text == "first") throw TranslationException(cause)
                        "translated"
                    }
                val first = TranslationSource("one", "first", "es", "first")
                val next = TranslationSource("two", "hello", "es", "first")
                session.request(first)
                runCurrent()
                assertEquals(cause, session.failure)
                assertFalse(first in session.renditions)

                session.requestAutomatic(listOf(first, next))
                runCurrent()
                assertEquals(listOf("first", "hello"), requests)
                assertEquals("translated", session.renditions[next]?.text)
                assertFalse(first in session.renditions)
            }
        }

    /** Specific service rejections tell the user how to recover. */
    @Test
    fun recoveryNoticeNamesTheFixForPerfectFailures() {
        val perfect =
            mapOf(
                TranslationFailure.MISSING_ENGINE to R.string.translation_install_perfect,
                TranslationFailure.MODEL_MISSING to R.string.translation_perfect_model_missing,
                TranslationFailure.UNSUPPORTED_LANGUAGE to R.string.translation_perfect_unsupported_language,
                TranslationFailure.INPUT_TOO_LONG to R.string.translation_perfect_input_too_long,
                TranslationFailure.ENGINE_BUSY to R.string.translation_perfect_busy,
                TranslationFailure.INCOMPATIBLE_ENGINE to R.string.translation_perfect_incompatible,
                TranslationFailure.CONNECTION to R.string.translation_perfect_connection_failed,
                TranslationFailure.SERVICE_DIED to R.string.translation_perfect_stopped,
                TranslationFailure.TIMEOUT to R.string.translation_perfect_stopped,
            )
        for ((failure, notice) in perfect) {
            assertEquals("$failure", notice, recoveryNotice(failure, TranslationProvider.PERFECT_OFFLINE_TRANSLATOR))
        }
    }
}
