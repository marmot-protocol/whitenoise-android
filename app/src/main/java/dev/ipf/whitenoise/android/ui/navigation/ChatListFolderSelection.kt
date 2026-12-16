package dev.ipf.whitenoise.android.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlin.reflect.KProperty

/**
 * The chat-list folder chosen for one account and runtime ([owner]). Accounts share system folder IDs such as
 * Archived, so every owner starts with no folder.
 *
 * The chat list is subcomposed under the shell, so it can recompose for a new account one pass before the shell
 * hands it that account's selection. A selection read while [liveOwner] differs from [owner] is therefore stale and
 * reads as no folder: the new account never composes, or later slides out of, the previous account's folder.
 */
@Stable
internal class ChatListFolderSelection(
    private val owner: Any,
    private val liveOwner: () -> Any,
) {
    private var folderId by mutableStateOf<String?>(null)

    /** Returns the selected folder, or `null` once the active account or runtime no longer matches [owner]. */
    operator fun getValue(
        thisRef: Any?,
        property: KProperty<*>,
    ): String? = folderId.takeIf { liveOwner() == owner }

    /** Selects [value] for [owner]. */
    operator fun setValue(
        thisRef: Any?,
        property: KProperty<*>,
        value: String?,
    ) {
        folderId = value
    }
}

/** A new, empty [ChatListFolderSelection] for each active account and runtime generation. */
@Composable
internal fun rememberChatListFolderSelection(appState: WhiteNoiseAppState): ChatListFolderSelection {
    val owner = appState.activeAccountRef to appState.runtimeGeneration
    return remember(owner) {
        ChatListFolderSelection(owner) { appState.activeAccountRef to appState.runtimeGeneration }
    }
}
