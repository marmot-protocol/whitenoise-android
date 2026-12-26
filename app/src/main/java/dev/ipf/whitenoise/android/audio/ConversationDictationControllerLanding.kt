package dev.ipf.whitenoise.android.audio

/**
 * The shell reports the screen it settled on, and null as soon as it leaves the screen or starts to go elsewhere. That
 * decides whether a recording that failed in the meantime needs a notice.
 */
internal fun ConversationDictationController.onShellLanded(landing: DictationLanding?) {
    this.landing = landing
    mentionUnseenRecovery()
}

/** The screen a person sees after they opened, unlocked or navigated the app. Without a [chat] it is any other one. */
internal data class DictationLanding(
    val chat: ConversationDictationKey?,
) {
    /** Whether that screen is the chat of [target], which shows its own recording. */
    fun shows(target: ConversationDictationTarget): Boolean {
        val own = ConversationDictationKey.from(target.accountRef, target.groupIdHex)
        return chat == own
    }
}
