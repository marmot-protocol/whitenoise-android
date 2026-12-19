package dev.ipf.whitenoise.android.state

import android.util.Log
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.BuildConfig

private const val REACTION_EVENT_KIND = 7uL

/** Read a raw message record from the recent store tail or kind-7 reaction history for [account]. */
internal suspend fun ConversationController.lookupMessageRecordFromStore(
    account: String,
    messageIdHex: String,
): AppMessageRecordFfi? {
    val result =
        runCatchingCancellable {
            appState.marmotIo { messages(account, group.groupIdHex, 120u, null) }.validRawMessage(messageIdHex)
                ?: appState
                    .marmotIo { messages(account, group.groupIdHex, 120u, listOf(REACTION_EVENT_KIND)) }
                    .validRawMessage(messageIdHex)
        }
    return result
        .onFailure {
            if (BuildConfig.DEBUG) Log.w("DMConversation", "lookup message failed", it)
        }.getOrNull()
}
