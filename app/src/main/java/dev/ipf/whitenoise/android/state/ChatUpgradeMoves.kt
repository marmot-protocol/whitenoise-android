package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import java.util.concurrent.ConcurrentHashMap

/** Remembers which upgraded chats of one chat list still have to move, and when discovery has to run again. */
internal class ChatUpgradeMoves(
    private val chats: ChatsController,
) {
    private val failedIds = ConcurrentHashMap.newKeySet<String>()
    private var unreadPasses = 0

    /** Retired chats whose last move did not finish. A move is retried until it works. */
    val failed: Set<String> get() = failedIds.toSet()

    /** A new binding starts over. */
    fun clear() {
        failedIds.clear()
        unreadPasses = 0
    }

    /** Records how the last move of chat [id] ended. */
    fun note(
        id: String,
        failed: Boolean,
    ) {
        if (failed) failedIds += id else failedIds -= id
    }

    /** Moves the choices of chat [id] when it has a successor. Returns false when the chat could not be read. */
    suspend fun attempt(id: String): Boolean {
        var read = true
        chats.readChatUpgrade(id) { label, requestedId ->
            runCatchingCancellable { chats.upgrades.read(label, requestedId) }
                .onFailure {
                    // A chat that no longer exists has nothing left to move.
                    if (it is MarmotKitException.UnknownGroup) note(id, failed = false) else read = false
                }.getOrThrow()
        }
        return read
    }

    /**
     * Whether discovery has to run again after a pass that left some chats [unread]. Such a chat may never become
     * readable, so that alone stops after [MAX_UNREAD_RETRIES] passes in a row.
     */
    fun needAnotherPass(unread: Boolean): Boolean {
        unreadPasses = if (unread) unreadPasses + 1 else 0
        return failedIds.isNotEmpty() || unreadPasses in 1..MAX_UNREAD_RETRIES
    }
}

private const val MAX_UNREAD_RETRIES = 7
