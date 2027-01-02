package dev.ipf.whitenoise.android.translation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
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

    @Test
    fun aBrieflyBusyProviderRetriesVisibleAutomaticTranslationOnce() =
        runTest {
            var calls = 0
            val session =
                translationTestSession(backgroundScope) {
                    if (++calls == 1) throw TranslationException(TranslationFailure.ENGINE_BUSY)
                    "hola"
                }
            val source = TranslationSource("one", "hello", "es", "first")
            session.requestAutomatic(listOf(source))
            runCurrent()
            assertEquals(1, calls)
            assertFalse(source in session.renditions)

            advanceTimeBy(500)
            runCurrent()
            assertEquals(2, calls)
            assertEquals("hola", session.renditions[source]?.text)
        }

    /** Manual Translate sends a supported implicit target even if the device locale is excluded. */
    @Test
    @Config(qualifiers = "ms")
    fun manualTranslateUsesTheSelectedProvidersDefaultTarget() =
        runTest {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val preferences = TranslationPreferences(context)
            preferences.selectProvider(TranslationProvider.PERFECT_OFFLINE_TRANSLATOR)
            assertEquals("ms", OfflineTranslatorLanguageCatalog.systemTarget())
            val session =
                ConversationTranslationSession(
                    scope = backgroundScope,
                    engine = { error("The pending request is inspected before the engine runs") },
                    ownerCurrent = { true },
                    implicitTarget = { OfflineTranslatorLanguageCatalog.systemTarget(preferences.provider()) },
                )
            val source = TranslationSource("one", "Bonjour", "", "first")
            val request = session.translateMessage(source)
            assertEquals(source.copy(target = "en"), request)
            assertEquals(setOf(request), session.pendingSources)
        }

    /** Specific service rejections tell the user how to recover. */
    @Test
    fun recoveryNoticeNamesTheFixForPerfectFailures() {
        val perfect =
            mapOf(
                TranslationFailure.MISSING_ENGINE to R.string.translation_install_perfect,
                TranslationFailure.MODEL_MISSING to R.string.translation_perfect_model_missing,
                TranslationFailure.UNSUPPORTED_LANGUAGE to R.string.translation_perfect_unsupported_language,
                TranslationFailure.UNSUPPORTED_MESSAGE_LANGUAGE to R.string.translation_perfect_unsupported_source,
                TranslationFailure.UNSUPPORTED_REQUEST_LANGUAGE to
                    R.string.translation_perfect_unsupported_request_language,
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

    /** Manual conversation and composer retries use the same provider-specific notice for an expired request. */
    @Test
    fun perfectDeadlineShowsTheBusyNoticeForManualRetries() {
        val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
        val deadline = TranslationFailure.REQUEST_DEADLINE

        assertEquals(R.string.translation_perfect_busy, composerFailureResource(deadline, provider))
        assertEquals(R.string.translation_perfect_busy, recoveryNotice(deadline, provider))
        assertEquals(
            R.string.translation_recovery_notice,
            recoveryNotice(deadline, TranslationProvider.OFFLINE_TRANSLATOR),
        )
    }
}
