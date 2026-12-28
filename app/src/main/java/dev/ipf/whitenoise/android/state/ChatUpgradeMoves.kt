package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.MarmotKitException
import java.util.concurrent.ConcurrentHashMap

/** How far one attempt to move a chat's choices got. Only an [Unsaved] move is retried without a limit. */
internal enum class UpgradeAttempt { Done, Unfinished, Unsaved }

/** Moves the choices of upgraded chats for one chat list, and decides when a discovery pass has to run again. */
internal class ChatUpgradeMoves(
    private val chats: ChatsController,
) {
    /** Chats whose last attempted move could not be saved. A chat that cannot be read afterwards still needs one. */
    private val unsaved = ConcurrentHashMap.newKeySet<String>()
    private var unfinishedPasses = 0

    /** A new binding starts over. */
    fun clear() {
        unsaved.clear()
        unfinishedPasses = 0
    }

    /** Moves the choices of chat [id] when it has a successor, and tells what is left to do. */
    suspend fun attempt(id: String): UpgradeAttempt {
        val failures = mutableListOf<Throwable>()
        chats.readChatUpgrade(
            id,
            moveFailed = {
                failures += it
                if (it.isUnsavedUpgrade) unsaved += id
            },
        ) { label, requestedId ->
            runCatchingCancellable { chats.upgrades.read(label, requestedId) }
                // A chat that no longer exists has nothing left to move.
                .onFailure { if (it !is MarmotKitException.UnknownGroup) failures += it }
                .getOrThrow()
        }
        if (failures.isEmpty()) unsaved -= id
        return when {
            failures.isEmpty() -> UpgradeAttempt.Done
            id in unsaved -> UpgradeAttempt.Unsaved
            else -> UpgradeAttempt.Unfinished
        }
    }

    /**
     * Whether a pass with these [attempts] has to run again. A chat that was left unfinished may never become
     * readable, and its move may never work, so that alone stops after [MAX_UNFINISHED_RETRIES] passes in a row.
     */
    fun needAnotherPass(attempts: Set<UpgradeAttempt>): Boolean {
        unfinishedPasses = if (UpgradeAttempt.Unfinished in attempts) unfinishedPasses + 1 else 0
        return UpgradeAttempt.Unsaved in attempts || unfinishedPasses in 1..MAX_UNFINISHED_RETRIES
    }
}

private const val MAX_UNFINISHED_RETRIES = 7
