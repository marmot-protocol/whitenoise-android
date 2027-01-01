package dev.ipf.whitenoise.android.audio

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Capture can end automatically before a person has chosen how to deliver its final text. */
internal class ConversationDictationCompletionIntent(
    private val currentTranslationLockGeneration: () -> Long?,
) {
    private enum class Phase { Open, Automatic, Explicit, Committed }

    private var phase by mutableStateOf(Phase.Open)
    var explicit by mutableStateOf(false)
        private set
    var mode by mutableStateOf<ConversationDictationDeliveryMode?>(null)
        private set

    @Volatile private var sendLockGeneration: Long? = null

    /** A translated Send keeps the lock generation from its delivery choice through admission. */
    fun translationAllowed(): Boolean = sendLockGeneration?.let { it == currentTranslationLockGeneration() } == true

    val canChooseExplicit: Boolean
        get() = phase != Phase.Committed

    /** The latest explicit gesture owns delivery until its synchronous claim. */
    fun choose(
        delivery: ConversationDictationDeliveryMode?,
        automatic: Boolean = false,
        lockGeneration: Long? = currentTranslationLockGeneration(),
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

    fun reset() {
        phase = Phase.Open
        sendLockGeneration = null
        mode = null
        explicit = false
    }
}
