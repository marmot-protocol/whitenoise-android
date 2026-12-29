package dev.ipf.whitenoise.android.state

/** What a tap does with the agent setup prompt. */
internal enum class AgentPromptAction { Copy, Share }

/**
 * A setup prompt tap waiting for its account. Only this process remembers it, so a restart never writes to the
 * clipboard or opens a share sheet by itself.
 */
internal class AgentPromptTap {
    var action: AgentPromptAction? = null

    /** Returns the waiting tap and forgets it, so it runs at most once. */
    fun take(): AgentPromptAction? = action.also { action = null }
}

/** Returns the setup prompt tap once, and only for the [account] that tap created. */
internal fun FirstRunChats.takePendingPrompt(account: String?): AgentPromptAction? =
    if (account != null && account == createdAccount) promptTap.take() else null
