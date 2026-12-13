package dev.ipf.whitenoise.android.state

/**
 * Captures the initiating account, handoff generation, and runtime so asynchronous relay publication notices
 * cannot leak into a replacement account or runtime.
 */
internal class RelayPublicationGuard(
    private val appState: WhiteNoiseAppState,
    private val account: String,
) {
    private val handoffGeneration = appState.accountSession.handoff.captureForAccount(account)
    private val runtimeGeneration = appState.runtimeGeneration

    fun isCurrent(): Boolean {
        val sameSession = handoffGeneration != null && appState.accountSession.handoff.isCurrent(handoffGeneration)
        return sameSession && appState.activeAccountRef == account && appState.runtimeGeneration == runtimeGeneration
    }

    inline fun runIfCurrent(action: () -> Unit) {
        if (isCurrent()) action()
    }
}
