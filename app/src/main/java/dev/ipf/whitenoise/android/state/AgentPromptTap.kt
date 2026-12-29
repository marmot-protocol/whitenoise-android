package dev.ipf.whitenoise.android.state

/** What a tap does with the agent setup prompt. */
internal enum class AgentPromptAction { Copy, Share }

/**
 * A setup prompt tap waiting for its account and the page that first start opens for it. Only this process remembers
 * it, so a restart never writes to the clipboard or opens a share sheet by itself.
 */
internal class AgentPromptTap {
    var action: AgentPromptAction? = null

    /** Returns the waiting tap and forgets it, so it runs at most once. */
    fun take(): AgentPromptAction? = action.also { action = null }

    /** Forgets the waiting tap, because the user left before it could run. */
    fun cancel() {
        action = null
    }
}

/** True while a waiting setup prompt tap still belongs to the app's state: unlocked, signed in and same account. */
internal fun WhiteNoiseAppState.keepsPendingPrompt(): Boolean {
    val account = activeAccountRef
    return !appLock.screenVisible &&
        !signOutInProgress &&
        !wipeInProgress &&
        (account == null || account == firstRunChats.createdAccount)
}

/**
 * Returns the setup prompt tap once, for the AI agents page that Chats opened to finish it. Chats takes the queued
 * action as it opens that page, so any earlier visit gets nothing and leaves the tap waiting.
 */
internal fun WhiteNoiseAppState.takePendingPrompt(): AgentPromptAction? {
    val ready = activeAccountRef != null && firstRunChats.pendingAction == null && keepsPendingPrompt()
    return if (ready) firstRunChats.promptTap.take() else null
}

/** Forgets the setup prompt tap once the AI agents page that Chats opened for it is left. */
internal fun WhiteNoiseAppState.leavePendingPrompt() {
    if (firstRunChats.pendingAction == null) firstRunChats.promptTap.cancel()
}
