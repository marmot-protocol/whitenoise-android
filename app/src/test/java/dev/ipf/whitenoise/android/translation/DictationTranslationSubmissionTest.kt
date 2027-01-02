package dev.ipf.whitenoise.android.translation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.translation.BoundTranslatorRequestTest.FakeTranslator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean

/** Exercise the shared text-submission check with the real provider adapters and fake services. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DictationTranslationSubmissionTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** A provider switch and a recalled request each stop before transaction submission. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun lastBinderCheckBlocksReselectedProviderAndRecalledDictation() =
        runBlocking {
            val provider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
            context.installReviewedPerfectTranslator()
            val preferences = TranslationPreferences(context)
            preferences.selectProvider(provider)
            val service = BoundPerfectTranslatorRequestTest.TestService()
            val boundContext = TranslationSubmissionContext(context, service, provider)

            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                withTimeout(5_000L) {
                    val engine = selectedTranslationEngine(boundContext)
                    assertEquals("你好", engine.translate("First", "en", "es"))
                    boundContext.beforeWorkerRead.set {
                        preferences.selectProvider(TranslationProvider.OFFLINE_TRANSLATOR)
                        preferences.selectProvider(provider)
                    }
                    val failure = runCatching { engine.translate("Second", "en", "es") }.exceptionOrNull()
                    assertEquals(TranslationFailure.UNVERIFIED_ENGINE, (failure as? TranslationException)?.failure)
                    assertEquals(listOf("First", "en", "es"), service.submission)

                    val reselected = selectedTranslationEngine(boundContext)
                    val dictated =
                        async(start = CoroutineStart.LAZY) {
                            translateWhileDictationOriginCurrent({ true }, { true }) {
                                reselected.translate("Recalled", "en", "es")
                            }
                        }
                    boundContext.beforeWorkerRead.set { dictated.cancel() }
                    dictated.join()
                    assertTrue(dictated.isCancelled)
                    awaitTranslatorBinderWorkers(provider)
                    assertEquals(listOf("First", "en", "es"), service.submission)
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** App Lock can revoke a dictated Send while the Binder worker reads the provider choice. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun lockingDuringTheFinalProviderReadKeepsDictationOffBinder() =
        runBlocking {
            val perfect = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
            val legacy = TranslationProvider.OFFLINE_TRANSLATOR
            context.installReviewedPerfectTranslator()
            context.installTranslationEngine("0.8.10", 352L, provider = legacy)
            val perfectService = BoundPerfectTranslatorRequestTest.TestService()
            val legacyService = FakeTranslator { _, reply -> reply.onTranslationResult("Hola") }

            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                for ((provider, service) in listOf(perfect to perfectService, legacy to legacyService)) {
                    withTimeout(5_000L) {
                        TranslationPreferences(context).selectProvider(provider)
                        val boundContext = TranslationSubmissionContext(context, service, provider)
                        val engine = selectedTranslationEngine(boundContext)
                        val unlocked = AtomicBoolean(true)
                        boundContext.beforeWorkerRead.set { unlocked.set(false) }

                        val result =
                            translateWhileDictationOriginCurrent(unlocked::get, unlocked::get) {
                                engine.translate("Private words", "en", "es")
                            }

                        assertFalse(unlocked.get())
                        assertNull(result)
                    }
                }
                assertNull(perfectService.submission)
                assertTrue(legacyService.submissions.isEmpty())
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** Neither adapter submits source text until the pending background probe grants admission. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun backgroundGraceCanFinishAtTheBinderBoundary() =
        runBlocking {
            val perfect = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
            val legacy = TranslationProvider.OFFLINE_TRANSLATOR
            context.installReviewedPerfectTranslator()
            context.installTranslationEngine("0.8.10", 352L, provider = legacy)
            val perfectService = BoundPerfectTranslatorRequestTest.TestService()
            val legacyService = FakeTranslator { _, reply -> reply.onTranslationResult("Hola") }
            val source = "Private words"

            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                for ((provider, service) in listOf(perfect to perfectService, legacy to legacyService)) {
                    withTimeout(5_000L) {
                        TranslationPreferences(context).selectProvider(provider)
                        val engine = selectedTranslationEngine(TranslationSubmissionContext(context, service, provider))
                        val admitted = AtomicBoolean(true)
                        val waiting = CompletableDeferred<Unit>()
                        val release = CompletableDeferred<Unit>()
                        val request =
                            async {
                                translateWhileDictationOriginCurrent(
                                    originCurrent = admitted::get,
                                    lockAllowsSubmission = admitted::get,
                                    awaitLockAdmission = {
                                        waiting.complete(Unit)
                                        release.await()
                                        admitted.get()
                                    },
                                ) {
                                    admitted.set(false)
                                    engine.translate(source, "en", "es")
                                }
                            }
                        waiting.await()
                        if (provider == perfect) assertNull(perfectService.submission)
                        if (provider == legacy) assertTrue(legacyService.submissions.isEmpty())
                        admitted.set(true)
                        release.complete(Unit)
                        assertEquals(if (provider == perfect) "你好" else "Hola", request.await())
                    }
                }
                assertEquals(listOf(source, "en", "es"), perfectService.submission)
                assertEquals(listOf(listOf(source, "en", "es")), legacyService.submissions)
            } finally {
                Dispatchers.resetMain()
            }
        }

    /** Both adapters recheck cancellation after the final permission read returns. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellationDuringTheFinalAppLockCheckKeepsDictationOffBothBinders() =
        runBlocking {
            val perfect = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR
            val legacy = TranslationProvider.OFFLINE_TRANSLATOR
            context.installReviewedPerfectTranslator()
            context.installTranslationEngine("0.8.10", 352L, provider = legacy)
            val perfectService = BoundPerfectTranslatorRequestTest.TestService()
            val legacyService = FakeTranslator { _, reply -> reply.onTranslationResult("Hola") }
            Dispatchers.setMain(Dispatchers.Unconfined)
            try {
                for ((provider, service) in listOf(perfect to perfectService, legacy to legacyService)) {
                    withTimeout(5_000L) {
                        TranslationPreferences(context).selectProvider(provider)
                        val engine = selectedTranslationEngine(TranslationSubmissionContext(context, service, provider))
                        val finalCheck = AtomicBoolean()
                        val request =
                            async(start = CoroutineStart.LAZY) {
                                val requestScope = this
                                translateWhileDictationOriginCurrent(
                                    originCurrent = { true },
                                    lockAllowsSubmission = {
                                        finalCheck.set(true)
                                        requestScope.cancel()
                                        true
                                    },
                                ) {
                                    engine.translate("Private words", "en", "es")
                                }
                            }
                        request.join()
                        assertTrue(finalCheck.get())
                        assertTrue(request.isCancelled)
                        awaitTranslatorBinderWorkers(provider)
                    }
                }
                assertNull(perfectService.submission)
                assertTrue(legacyService.submissions.isEmpty())
            } finally {
                Dispatchers.resetMain()
            }
        }
}
