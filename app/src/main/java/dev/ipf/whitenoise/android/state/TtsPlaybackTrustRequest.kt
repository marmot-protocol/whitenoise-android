package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.audio.tts.EngineTrust
import dev.ipf.whitenoise.android.audio.tts.TtsEngineHandle
import kotlinx.coroutines.CompletableDeferred

/** One visible consent request, used on the main thread by the dialog and playback. */
internal class TtsPlaybackTrustRequest(
    private val ownerIsCurrent: () -> Boolean,
) {
    private val answer = CompletableDeferred<Boolean>()
    private var dismissed = false

    /** True when the reader dismissed the question, not when the app retired it. */
    var declined = false
        private set

    /** Rejects dismissed questions and questions whose playback owner has retired. */
    fun isCurrent(): Boolean = !dismissed && ownerIsCurrent()

    /** Completes this question once, refusing affirmative answers from a retired owner. */
    fun respond(proceed: Boolean) {
        if (!proceed) dismissed = true
        answer.complete(proceed && isCurrent())
    }

    /** The reader's own refusal; it counts as a Stop, so auto-read does not ask again for every arrival. */
    fun decline() {
        if (!answer.isCompleted) declined = true
        respond(false)
    }

    /** Checks that an affirmative answer still belongs to the current playback owner. */
    suspend fun awaitApproval(): Boolean = answer.await() && isCurrent()
}

/** Serializes the app's first-use warning without owning the engine or speech queue. */
internal class TtsPlaybackTrustConsent(
    private val readAloud: AppReadAloud,
    private val attachedHandle: () -> TtsEngineHandle?,
) {
    private var approvedHandle: TtsEngineHandle? = null
    private var approvedGeneration: Long? = null

    var pending by mutableStateOf<TtsPlaybackTrustRequest?>(null)
        private set

    /** Reports whether the attached connection can receive text without a new prompt. */
    fun needsAcknowledgment(): Boolean = attachedHandle()?.let(::needsAcknowledgment) == true

    /** Android does not attest the playback publisher. Approval is limited to this connection and account. */
    private fun needsAcknowledgment(handle: TtsEngineHandle): Boolean {
        if (handle.isCurrentVerifiedLocal()) return false
        return approvedHandle !== handle ||
            approvedGeneration?.let(readAloud.host.accountSwitchHandoff::isCurrent) != true
    }

    /** A connection to a signer-verified on-device engine keeps text on the device, so it needs no consent. */
    private fun TtsEngineHandle.isCurrentVerifiedLocal(): Boolean {
        if (trust != EngineTrust.Local || !connectedPackageVerified) return false
        return providerRouteIsCurrent()
    }

    /** A replacement connection cannot inherit consent from an inferred package. */
    fun onHandleReplaced() {
        approvedHandle = null
        approvedGeneration = null
        cancel()
    }

    /** Dismisses any pending question before its playback owner retires. */
    fun cancel() {
        pending?.respond(false)
    }

    /** Waits for consent only when the current engine connection requires it. */
    suspend fun confirm(isCurrent: () -> Boolean): Boolean {
        if (!isCurrent()) return false
        val handle = attachedHandle()
        return if (handle == null || !needsAcknowledgment(handle)) true else requestApproval(handle, isCurrent)
    }

    /** Binds approval to this engine connection, account generation, and playback request. */
    private suspend fun requestApproval(
        handle: TtsEngineHandle,
        isCurrent: () -> Boolean,
    ): Boolean {
        val accountGeneration = readAloud.host.accountSwitchHandoff.capture()
        val accountIsCurrent = readAloud.captureTtsAccountOwner(readAloud.host.activeAccountRef)
        val playbackIsCurrent = readAloud.ttsController.speechStartProjectionGuard()
        val question =
            TtsPlaybackTrustRequest {
                attachedHandle() === handle &&
                    accountIsCurrent() &&
                    !readAloud.host.appLockScreenVisible &&
                    playbackIsCurrent() &&
                    isCurrent()
            }
        if (pending != null || !question.isCurrent()) return false
        pending = question
        return try {
            if (!question.awaitApproval()) {
                if (question.declined) readAloud.ttsReaderStops++
                false
            } else {
                approvedHandle = handle
                approvedGeneration = accountGeneration
                true
            }
        } finally {
            if (pending === question) pending = null
        }
    }
}

/** Captures a conversation's account before any suspending speech projection. */
internal fun WhiteNoiseAppState.captureTtsAccountOwner(account: String?): () -> Boolean =
    readAloud.captureTtsAccountOwner(
        account,
    )
