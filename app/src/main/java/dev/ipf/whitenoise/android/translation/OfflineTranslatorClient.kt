package dev.ipf.whitenoise.android.translation

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import dev.davidv.translator.ITranslationService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resumeWithException
import app.offlinetranslator.aidl.ITranslationService as PerfectTranslationService

/** Capture the device choice once, then resolve only that package off the UI thread. */
internal suspend fun selectedTranslationEngine(context: Context): TranslationEngine {
    val selection = TranslationPreferences(context).providerSelection()
    return withContext(Dispatchers.IO) { OfflineTranslatorClient(context.applicationContext, selection) }
}

/** One bound service per request. Cancellation invalidates its private callback and always unbinds. */
internal class OfflineTranslatorClient(
    private val context: Context,
    private val selection: TranslationProviderSelection = TranslationPreferences(context).providerSelection(),
) : TranslationEngine {
    private val provider = selection.provider
    private val service = discoverOfflineTranslator(context, provider)
    override val identity = service.identity
    override val trust = TranslationTrust.LOCAL

    /** Keep Perfect's pending work inside White Noise so scrolling can cancel it before it reaches the provider. */
    override suspend fun translate(
        text: String,
        source: String,
        target: String,
    ): String =
        when (provider) {
            TranslationProvider.OFFLINE_TRANSLATOR ->
                withTimeoutOrNull(provider.requestTimeoutMs) {
                    translateRequest(text, source, target)
                } ?: throw TranslationException(TranslationFailure.TIMEOUT)
            TranslationProvider.PERFECT_OFFLINE_TRANSLATOR -> translatePerfectRequest(text, source, target)
        }

    /** Reuse the incoming message's deadline, or start one for a standalone provider call. */
    private suspend fun translatePerfectRequest(
        text: String,
        source: String,
        target: String,
    ): String {
        val deadline = currentCoroutineContext()[PerfectTranslationDeadline]
        val call = deadline ?: PerfectTranslationDeadline()
        val translate: suspend () -> String = {
            perfectRequests.withPermit { call.whileProviderOwnsSlot { translateRequest(text, source, target) } }
        }
        return if (deadline != null) translate() else call.within(translate)
    }

    /** Binds for this request only, submitting nothing the discovered release's own catalog cannot resolve. */
    private suspend fun translateRequest(
        text: String,
        source: String,
        target: String,
    ): String =
        withContext(Dispatchers.Main) {
            val connectionResult = CompletableDeferred<IBinder>()
            val translationResult = AtomicReference<CompletableDeferred<*>>(CompletableDeferred<Unit>())
            val connection = translationServiceConnection(connectionResult) { translationResult.get() }
            var bound = false
            var binder: IBinder? = null
            val death =
                IBinder.DeathRecipient {
                    translationResult.get().completeExceptionally(TranslationException(TranslationFailure.SERVICE_DIED))
                }
            try {
                verifyProvider()
                bound =
                    context.bindService(
                        Intent(provider.action).setComponent(service.component),
                        connection,
                        Context.BIND_AUTO_CREATE,
                    )
                if (!bound) throw TranslationException(TranslationFailure.CONNECTION)
                val connected = connectionResult.await()
                binder = connected
                connected.linkToDeath(death, 0)
                val descriptor = runTranslatorBinderCall(provider) { connected.interfaceDescriptor }
                if (descriptor != provider.descriptor) {
                    throw TranslationException(TranslationFailure.INCOMPATIBLE_ENGINE)
                }
                val prepareSubmission: suspend (CompletableDeferred<*>) -> Unit = {
                    val previous = translationResult.getAndSet(it)
                    if (previous !== it) previous.cancel()
                    verifyProvider()
                }
                val translated = translateBoundService(connected, text, source, target, prepareSubmission)
                verifyProvider()
                translated
            } catch (_: RemoteException) {
                throw TranslationException(TranslationFailure.SERVICE_DIED)
            } finally {
                connectionResult.cancel()
                translationResult.get().cancel()
                binder?.let { runCatching { it.unlinkToDeath(death, 0) } }
                if (bound) runCatching { context.unbindService(connection) }
            }
        }

    /** Interpret the verified Binder using the selected provider's contract. */
    private suspend fun translateBoundService(
        binder: IBinder,
        text: String,
        source: String,
        target: String,
        prepareSubmission: suspend (CompletableDeferred<*>) -> Unit,
    ): String {
        val requestContext = currentCoroutineContext()
        val dictationOrigin = requestContext[DictationTranslationOrigin]
        val noteSubmission = requestContext[PerfectTranslationDeadline]?.submissionObserver()
        val beforeTextSubmission: () -> Unit = {
            dictationOrigin?.checkCurrent(requestContext)
            verifyProviderSelection()
            requestContext.ensureActive()
            dictationOrigin?.checkLockBeforeSubmission()
            requestContext.ensureActive()
            noteSubmission?.invoke()
        }
        return when (provider) {
            TranslationProvider.OFFLINE_TRANSLATOR ->
                translateOnBoundTranslator(
                    ITranslationService.Stub.asInterface(binder),
                    service.engineVersion,
                    text,
                    source,
                    target,
                    beforeTextSubmission = beforeTextSubmission,
                    prepareSubmission = prepareSubmission,
                )
            TranslationProvider.PERFECT_OFFLINE_TRANSLATOR ->
                translateOnBoundPerfectTranslator(
                    PerfectTranslationService.Stub.asInterface(binder),
                    text,
                    source,
                    target,
                    beforeTextSubmission = beforeTextSubmission,
                    prepareSubmission = prepareSubmission,
                )
        }
    }

    /** Stop before submission or display if the choice or reviewed installed service changed. */
    private suspend fun verifyProvider() {
        withContext(Dispatchers.IO) {
            if (discoverOfflineTranslator(context, provider) != service) {
                throw TranslationException(TranslationFailure.UNVERIFIED_ENGINE)
            }
            verifyProviderSelection()
        }
    }

    /** Admit the text on the Binder worker using the choice that is current at submission. */
    private fun verifyProviderSelection() {
        if (TranslationPreferences(context).providerSelection() != selection) {
            throw TranslationException(TranslationFailure.UNVERIFIED_ENGINE)
        }
    }
}

// Perfect runs one inference at a time and shares its short queue with other callers.
private val perfectRequests = Semaphore(1)

// A synchronous Binder stall can outlive cancellation. Each provider has its own bounded workers,
// so switching to another app can still translate while the original provider is stalled.
@Suppress("MissingUseCall") // The app process owns the pools and idle workers time out.
private val translatorBinderExecutors =
    TranslationProvider.entries.associateWith { provider ->
        ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, ArrayBlockingQueue(2)) { operation ->
            Thread(operation, "translator-binder-${provider.packageName}").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }

internal suspend fun <T> runTranslatorBinderCall(
    provider: TranslationProvider,
    operation: () -> T,
): T =
    suspendCancellableCoroutine { continuation ->
        try {
            val future =
                translatorBinderExecutors.getValue(provider).submit {
                    if (!continuation.isActive) return@submit
                    // Relay the executor's exact outcome; only Binder death changes its public failure type.
                    val result = runCatching(operation)
                    if (result.exceptionOrNull() is RemoteException) {
                        continuation.resumeWithException(TranslationException(TranslationFailure.SERVICE_DIED))
                    } else {
                        continuation.resumeWith(result)
                    }
                }
            continuation.invokeOnCancellation { future.cancel(true) }
        } catch (_: RejectedExecutionException) {
            continuation.resumeWithException(TranslationException(TranslationFailure.CONNECTION))
        }
    }

/** Cancellation must never hold up the deadline or unbind behind another synchronous transaction. */
internal fun cancelTranslatorRequest(
    provider: TranslationProvider,
    cancel: () -> Unit,
) {
    try {
        translatorBinderExecutors.getValue(provider).execute { runCatching(cancel) }
    } catch (_: RejectedExecutionException) {
        // Unbinding still releases this request's service connection.
    }
}

/** Complete both connection and active request waiters when Android disconnects the service. */
private fun translationServiceConnection(
    connected: CompletableDeferred<IBinder>,
    result: () -> CompletableDeferred<*>,
): ServiceConnection =
    object : ServiceConnection {
        override fun onServiceConnected(
            name: ComponentName,
            service: IBinder,
        ) {
            connected.complete(service)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            connected.completeExceptionally(TranslationException(TranslationFailure.SERVICE_DIED))
            result().completeExceptionally(TranslationException(TranslationFailure.SERVICE_DIED))
        }

        override fun onNullBinding(name: ComponentName) {
            connected.completeExceptionally(TranslationException(TranslationFailure.INCOMPATIBLE_ENGINE))
        }

        override fun onBindingDied(name: ComponentName) {
            onServiceDisconnected(name)
        }
    }
