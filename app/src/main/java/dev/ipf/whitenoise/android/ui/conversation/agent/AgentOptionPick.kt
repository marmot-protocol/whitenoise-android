package dev.ipf.whitenoise.android.ui.conversation.agent

/** What tapping an option does: select it for Send answer, answer at once, or drop its label in the composer. */
internal enum class AgentOptionPick {
    Select,
    Send,
    InsertDraft,
    ;

    companion object {
        fun of(
            quickPick: Boolean,
            insertsDraft: Boolean,
        ): AgentOptionPick =
            when {
                insertsDraft -> InsertDraft
                quickPick -> Send
                else -> Select
            }
    }
}
