package dev.ipf.whitenoise.android.state

/** Host-started state and monotonic resume generation so quick stop/start transitions never skip resume sweeps. */
internal data class ConversationHostStartState(
    val started: Boolean = true,
    val startGeneration: Long = 0L,
) {
    /** True when the host stopped or started a newer resume generation since [observedGeneration]. */
    fun interruptsSweepWait(observedGeneration: Long): Boolean = !started || startGeneration != observedGeneration
}
