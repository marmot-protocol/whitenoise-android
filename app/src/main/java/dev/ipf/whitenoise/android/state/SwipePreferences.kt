package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal enum class SwipeBinding { MessageLeft, MessageRight, ChatLeft, ChatRight }

internal enum class SwipeAction { Default, Off, Reply, Forward, React, ReadUnread, MuteUnmute, PinUnpin }

internal data class SwipePreferenceState(
    val messageLeft: SwipeAction = SwipeAction.Default,
    val messageRight: SwipeAction = SwipeAction.Default,
    val chatLeft: SwipeAction = SwipeAction.Off,
    val chatRight: SwipeAction = SwipeAction.Off,
    val pullUnread: Boolean = true,
    val flipToShowQr: Boolean = false,
    val doubleTapReaction: String? = null,
) {
    fun choice(binding: SwipeBinding): SwipeAction =
        when (binding) {
            SwipeBinding.MessageLeft -> messageLeft
            SwipeBinding.MessageRight -> messageRight
            SwipeBinding.ChatLeft -> chatLeft
            SwipeBinding.ChatRight -> chatRight
        }

    fun resolved(
        binding: SwipeBinding,
        rtl: Boolean,
    ): SwipeAction {
        val action = choice(binding)
        if (action != SwipeAction.Default) return action
        val defaultReply = if (rtl) SwipeBinding.MessageLeft else SwipeBinding.MessageRight
        return if (binding == defaultReply) SwipeAction.Reply else SwipeAction.Off
    }
}

/** Observable platform preferences; unknown or wrong-domain saved values fall back independently. */
internal class SwipePreferences(
    private val preferences: SharedPreferences,
) {
    var state by mutableStateOf(read())
        private set

    fun set(
        binding: SwipeBinding,
        action: SwipeAction,
    ) {
        require(action in choices(binding))
        preferences.edit().putString(key(binding), action.name).apply()
        state = read()
    }

    fun setPullUnread(enabled: Boolean) {
        preferences.edit().putBoolean("pull_unread", enabled).apply()
        state = read()
    }

    fun setFlipToShowQr(enabled: Boolean) {
        preferences.edit().putBoolean(FLIP_TO_SHOW_QR_KEY, enabled).apply()
        state = read()
    }

    /** Stores an explicit shortcut on this device. A missing choice keeps double-tap read-aloud. */
    fun setDoubleTapReaction(emoji: String?) {
        preferences.edit().putString(DOUBLE_TAP_REACTION_KEY, emoji).apply()
        state = read()
    }

    fun reset() {
        preferences
            .edit()
            .also { edit ->
                SwipeBinding.entries.forEach { edit.remove(key(it)) }
                edit.remove("pull_unread").remove(FLIP_TO_SHOW_QR_KEY).remove(DOUBLE_TAP_REACTION_KEY)
            }.apply()
        state = SwipePreferenceState()
    }

    private fun read(): SwipePreferenceState {
        fun value(binding: SwipeBinding): SwipeAction {
            val stored = readPrefSafe(null) { preferences.getString(key(binding), null) }
            return choices(binding).firstOrNull { it.name == stored } ?: choices(binding).first()
        }
        return SwipePreferenceState(
            value(SwipeBinding.MessageLeft),
            value(SwipeBinding.MessageRight),
            value(SwipeBinding.ChatLeft),
            value(SwipeBinding.ChatRight),
            readPrefSafe(true) { preferences.getBoolean("pull_unread", true) },
            readPrefSafe(false) { preferences.getBoolean(FLIP_TO_SHOW_QR_KEY, false) },
            readPrefSafe(null) { preferences.getString(DOUBLE_TAP_REACTION_KEY, null) }?.takeIf { it.isNotBlank() },
        )
    }

    companion object {
        private const val DOUBLE_TAP_REACTION_KEY = "double_tap_reaction"
        private const val FLIP_TO_SHOW_QR_KEY = "flip_to_show_qr"

        fun choices(binding: SwipeBinding): List<SwipeAction> =
            when (binding) {
                SwipeBinding.MessageLeft, SwipeBinding.MessageRight ->
                    listOf(
                        SwipeAction.Default,
                        SwipeAction.Off,
                        SwipeAction.Reply,
                        SwipeAction.Forward,
                        SwipeAction.React,
                    )
                SwipeBinding.ChatLeft, SwipeBinding.ChatRight ->
                    listOf(SwipeAction.Off, SwipeAction.ReadUnread, SwipeAction.MuteUnmute, SwipeAction.PinUnpin)
            }

        private fun key(binding: SwipeBinding): String = "swipe_action_" + binding.name
    }
}
