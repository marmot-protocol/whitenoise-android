package dev.ipf.whitenoise.android.translation

import android.os.IInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.offlinetranslator.aidl.ITranslationCallback
import app.offlinetranslator.aidl.ITranslationService
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

/** Runs the generated AIDL transaction path on Android, without needing a downloaded model in CI. */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class PerfectTranslatorBinderDeviceTest {
    /** Exercise the generated Binder proxy for model readiness, cancellation and an early reply. */
    @Test
    fun blockedRequestsNeverSubmitAndAnAcceptedRequestCancelsById() =
        runBlocking {
            val binder = BinderService()
            val proxy = ITranslationService.Stub.asInterface(binder)
            assertFalse(proxy === binder)
            val noModel = runCatching { request(proxy) }.exceptionOrNull() as TranslationException
            assertEquals(TranslationFailure.MODEL_MISSING, noModel.failure)
            assertFalse(binder.submission.isCompleted)

            binder.installed = true
            val translation = async { request(proxy) }
            val callback = withTimeout(5_000) { binder.submission.await() }
            translation.cancelAndJoin()
            assertEquals(REQUEST, withTimeout(5_000) { binder.cancellation.await() })
            callback.onTranslationResult(REQUEST, "¿Cómo estás?", "en")
            assertEquals(true, translation.isCancelled)

            binder.replyImmediately = true
            assertEquals("¿Cómo estás?", request(proxy))
        }

    /** Bound the device smoke request to one proxy submission. */
    private suspend fun request(service: ITranslationService): String =
        withTimeout(5_000) { translateOnBoundPerfectTranslator(service, "How are you?", "", "es") {} }

    private class BinderService : ITranslationService.Stub() {
        val submission = CompletableDeferred<ITranslationCallback>()
        val cancellation = CompletableDeferred<String>()

        @Volatile
        var installed = false

        @Volatile
        var replyImmediately = false

        /** Force Stub.asInterface to construct a transaction proxy even in the fixture process. */
        override fun queryLocalInterface(descriptor: String): IInterface? = null

        /** Expose the supported v1 contract. */
        override fun getProtocolVersion(): Int = 1

        /** Read the fixture readiness flag toggled by the test. */
        override fun isModelInstalled(): Boolean = installed

        /** Advertise the exact pair the request uses. */
        override fun getSupportedLanguages(): Array<String> = arrayOf("en", "es")

        /** Record and validate the transaction before returning its request ID. */
        override fun translate(
            text: String?,
            fromLanguage: String?,
            toLanguage: String?,
            callback: ITranslationCallback?,
        ): String {
            assertEquals("How are you?", text)
            assertEquals("", fromLanguage)
            assertEquals("es", toLanguage)
            val client = checkNotNull(callback)
            if (replyImmediately) {
                client.onTranslationResult(REQUEST, "¿Cómo estás?", "en")
            } else {
                submission.complete(client)
            }
            return REQUEST
        }

        /** Report the ID passed through the generated cancellation transaction. */
        override fun cancel(requestId: String): Boolean = cancellation.complete(requestId)
    }

    private companion object {
        const val REQUEST = "perfect-request"
    }
}
