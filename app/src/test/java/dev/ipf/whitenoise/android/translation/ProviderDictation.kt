package dev.ipf.whitenoise.android.translation

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.SharedPreferences
import android.os.IBinder
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.audio.ConversationDictationControllerHarness
import dev.ipf.whitenoise.android.audio.ConversationDictationKey
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslation
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslationBinding
import dev.ipf.whitenoise.android.audio.ConversationDictationTranslationChoice
import dev.ipf.whitenoise.android.audio.composerTranslationBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Bind a fake provider and intercept the last worker-side read of the selected provider. */
internal class TranslationSubmissionContext(
    context: Context,
    private val service: IBinder,
    private val provider: TranslationProvider,
) : ContextWrapper(context) {
    val beforeWorkerRead = AtomicReference<(() -> Unit)?>()

    override fun getApplicationContext(): Context = this

    override fun getSharedPreferences(
        name: String,
        mode: Int,
    ): SharedPreferences {
        if (Thread.currentThread().name == "translator-binder-${provider.packageName}") {
            beforeWorkerRead.getAndSet(null)?.invoke()
        }
        return super.getSharedPreferences(name, mode)
    }

    override fun bindService(
        intent: Intent,
        connection: ServiceConnection,
        flags: Int,
    ): Boolean {
        connection.onServiceConnected(checkNotNull(intent.component), service)
        return true
    }

    override fun unbindService(connection: ServiceConnection) = Unit
}

/** Join work already submitted to the two Binder workers, including calls whose caller cancelled. */
internal suspend fun awaitTranslatorBinderWorkers(
    provider: TranslationProvider = TranslationProvider.PERFECT_OFFLINE_TRANSLATOR,
) =
    coroutineScope {
        val entered = CountDownLatch(2)
        List(2) {
            async {
                runTranslatorBinderCall(provider) {
                    entered.countDown()
                    check(entered.await(5L, TimeUnit.SECONDS))
                }
            }
        }.awaitAll()
    }

/** Drives a genuine controller Send with a replaceable composer and a separate origin lifetime. */
internal class ProviderDictation(
    private val scope: CoroutineScope,
    private val client: OfflineTranslatorClient,
    mounted: Boolean = true,
    initialReply: String? = null,
) : ConversationDictationControllerHarness() {
    enum class ComposerTransition { PAUSE, UNMOUNT, REMOUNT }

    val sent = mutableListOf<String>()
    val originCurrent = AtomicBoolean(true)
    val currentReply = AtomicReference(initialReply)

    var started = false
        private set

    var blocked = false
        private set

    private var resumed = true
    private val mainThread = Thread.currentThread()
    private val composerMounted = AtomicBoolean(mounted)
    private val originKey = ConversationDictationKey.from(ACCOUNT, GROUP)
    private val choice = ConversationDictationTranslationChoice("es")
    private val case =
        fixture(
            TextFieldValue(""),
            targetReplyAvailable = { reply ->
                check(Thread.currentThread() === mainThread) { "The mounted reply must be read on Main" }
                if (composerMounted.get()) currentReply.get() == reply else null
            },
            targetValidationScope = scope,
            sendTranscriptIfOriginUnchanged = { request ->
                request.beginDispatch().also { if (it) sent += request.payload }
            },
            detachedTranslation = { _, selected ->
                ConversationDictationTranslation(selected, { 1L.takeIf { originCurrent.get() } }) { text ->
                    client.translate(text, "", "es")
                }
            },
            onSendBlocked = { blocked = true },
        )
    private val composer = if (mounted) mount() else null

    init {
        assertTrue(case.controller.requestStart(ACCOUNT, GROUP, TextFieldValue(""), initialReply, choice))
        case.controller.send()
        case.platform.listener.onResult("Dictation")
    }

    /** Remove visibility without changing the app-level origin or the user's translation choice. */
    fun leave(transition: ComposerTransition) {
        resumed = false
        val mounted = checkNotNull(composer)
        mounted.invalidate()
        if (transition != ComposerTransition.PAUSE) {
            composerMounted.set(false)
            case.controller.composerTranslationBinding = null
            mounted.close(userInitiated = false)
        }
        if (transition == ComposerTransition.REMOUNT) {
            resumed = true
            composerMounted.set(true)
            mount()
        }
    }

    /** The failed Send never reaches the transport and its source words remain available. */
    fun assertKeptInDraft() {
        assertTrue(sent.isEmpty())
        assertEquals("Dictation", case.drafts.getValue(key()).text)
    }

    /** Installs the same choice on a new composer scope. */
    private fun mount(): ComposerTranslationState {
        val state = ComposerTranslationState(scope, { client.also { started = true } }, { resumed }, "es")
        state.toggle()
        case.controller.composerTranslationBinding =
            ConversationDictationTranslationBinding(originKey) {
                state.dictationTranslation { resumed }
            }
        return state
    }
}
