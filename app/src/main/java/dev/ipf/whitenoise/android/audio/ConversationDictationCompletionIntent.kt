package dev.ipf.whitenoise.android.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.audio.ConversationDictationController.Companion.PROCESSING_TIMEOUT_MILLIS
import kotlinx.coroutines.withTimeoutOrNull

internal fun interface DictationTranslationAppLock {
    /** Returns the lock generation only when App Lock currently permits dictation work. */
    fun admittedGeneration(): Long?

    /**
     * Captures the generation for a Send choice while work is admitted or verification for that generation is pending.
     */
    fun captureGeneration(): Long? = admittedGeneration()

    /** Waits for the pending background credential probe matching the expected generation. */
    suspend fun awaitBackgroundGrace(generation: Long): Boolean = false
}

/** Capture can end automatically before a person has chosen how to deliver its final text. */
internal class ConversationDictationCompletionIntent(
    private val translationAppLock: DictationTranslationAppLock,
) {
    private enum class Phase { Open, Automatic, Explicit, Committed }

    private var phase by mutableStateOf(Phase.Open)
    var explicit by mutableStateOf(false)
        private set
    var mode by mutableStateOf<ConversationDictationDeliveryMode?>(null)
        private set

    @Volatile private var sendLockGeneration: Long? = null

    /** A translated Send keeps the lock generation from its delivery choice through admission. */
    fun translationAllowed(): Boolean {
        val generation = sendLockGeneration
        return generation != null && generation == translationAppLock.admittedGeneration()
    }

    /** Waits at most one processing interval for the captured Send to regain App Lock admission. */
    suspend fun awaitTranslationAdmission(): Boolean {
        if (translationAllowed()) return true
        val generation = sendLockGeneration ?: return false
        val verified =
            withTimeoutOrNull(PROCESSING_TIMEOUT_MILLIS) {
                translationAppLock.awaitBackgroundGrace(generation)
            }
        return verified == true && translationAllowed()
    }

    val canChooseExplicit: Boolean
        get() = phase != Phase.Committed

    /** The latest explicit gesture owns delivery until its synchronous claim. */
    fun choose(
        delivery: ConversationDictationDeliveryMode?,
        automatic: Boolean = false,
        lockGeneration: Long? = translationAppLock.captureGeneration(),
    ): Boolean {
        if (!canChooseExplicit || (automatic && phase != Phase.Open)) return false
        sendLockGeneration = lockGeneration.takeIf { delivery == ConversationDictationDeliveryMode.SendOnFinish }
        mode = delivery
        explicit = !automatic
        phase = if (automatic) Phase.Automatic else Phase.Explicit
        return true
    }

    val committed: Boolean
        get() = phase == Phase.Committed

    fun commit() {
        phase = Phase.Committed
    }

    /** Clears the delivery choice and lock generation for the next capture. */
    fun reset() {
        phase = Phase.Open
        sendLockGeneration = null
        mode = null
        explicit = false
    }
}
