package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.R

/** One person's place in [account]'s follow list: the confirmed answer, and the choice still being sent over it. */
internal class ProfileFollow(
    val account: String,
    val hex: String,
    confirmed: Boolean?,
) {
    /** What the follow list says, or null while it is unknown. */
    var confirmed by mutableStateOf(confirmed)

    /** The latest tapped choice while a write is out, otherwise null. */
    var wanted by mutableStateOf<Boolean?>(null)

    /** The notice for a choice that could not be saved, until an open profile shows it. */
    var failure by mutableStateOf<ToastMessage?>(null)

    /** What the profile shows. */
    val following: Boolean? get() = wanted ?: confirmed
}

/**
 * Sends follow choices from the profile in app-owned work, so they outlive the sheet. Each person has at most one
 * write out; a choice made meanwhile is sent after it, and only if it still differs from the confirmed answer.
 */
internal class AppProfileFollows(
    private val appState: WhiteNoiseAppState,
    private val onFollowListChanged: () -> Unit,
) {
    private class Sending(
        val follow: ProfileFollow,
        val runtime: HostPerformanceRuntimeOwner,
    )

    private val sending = mutableMapOf<Pair<String, String>, Sending>()

    /** The follow [account] is still sending for [hex], or a new one that starts from [seed]. */
    fun follow(
        account: String,
        hex: String,
        seed: Boolean?,
    ): ProfileFollow = sendingNow(account, hex) ?: ProfileFollow(account, hex, seed)

    /** Reads the confirmed answer, dropping one that a choice, a follow change or a new runtime has overtaken. */
    suspend fun confirm(follow: ProfileFollow) {
        val runtime = appState.captureHostPerformanceRuntimeOwner() ?: return
        val revision = appState.relationshipRevision
        val answer =
            runCatchingCancellable { appState.marmotIo { isFollowing(follow.account, follow.hex) } }.getOrNull()
        val overtaken = follow.wanted != null || revision != appState.relationshipRevision
        if (answer != null && !overtaken && appState.ownsHostPerformanceRuntimeOwner(runtime)) {
            follow.confirmed = answer
        }
    }

    /** Shows the opposite choice at once and sends it, or leaves it for the write already out to send next. */
    fun toggle(follow: ProfileFollow) {
        val next = follow.following?.not() ?: return
        val inFlight = sendingNow(follow.account, follow.hex)
        if (inFlight != null) {
            if (inFlight === follow) follow.wanted = next
            return
        }
        val runtime = appState.captureHostPerformanceRuntimeOwner() ?: return reportFailure(follow)
        val started = Sending(follow, runtime)
        follow.wanted = next
        sending[follow.account to follow.hex] = started
        appState.launchMutation {
            try {
                sendWanted(started)
            } finally {
                val key = follow.account to follow.hex
                sending.remove(key, started)
                // After a runtime replacement, a newer send may already hold this follow's next choice.
                if (sending[key]?.follow !== follow) follow.wanted = null
            }
        }
    }

    /**
     * Writes until the confirmed answer matches the latest choice or that choice fails. A result from a replaced
     * runtime is ignored. A change saved for an account that is no longer active still invalidates follow lists.
     */
    private suspend fun sendWanted(sending: Sending) {
        val follow = sending.follow
        var failed = false
        while (!failed) {
            val sent = follow.wanted
            if (sent == null || sent == follow.confirmed || !canSend(sending)) break
            val result = runCatchingCancellable { publish(follow, sent) }
            when {
                !appState.ownsHostPerformanceRuntimeOwner(sending.runtime) -> Unit
                result.isSuccess -> {
                    follow.confirmed = sent
                    onFollowListChanged()
                }
                else -> failed = follow.wanted == sent
            }
        }
        if (failed) reportFailure(follow)
    }

    /** Publishes one choice; the SDK reads the current follow list first and returns once its own copy is updated. */
    private suspend fun publish(
        follow: ProfileFollow,
        following: Boolean,
    ) {
        appState.marmotIo {
            if (following) followUser(follow.account, follow.hex) else unfollowUser(follow.account, follow.hex)
        }
    }

    /**
     * Whether the choice may still be written: its runtime is current and its account is signed in. A sign-out keeps
     * the runtime, so the account is checked too, during the sign-out and after it. The account need not be active.
     */
    private fun canSend(sending: Sending): Boolean =
        appState.ownsHostPerformanceRuntimeOwner(sending.runtime) &&
            appState.signedInAccountEligible(sending.follow.account)

    /** Reports a lost choice app-wide, so it is seen with the profile closed, unless its account is not active. */
    private fun reportFailure(follow: ProfileFollow) {
        val active = appState.activeAccountRef == follow.account
        if (!active || appState.accountSession.handoff.captureForAccount(follow.account) == null) return
        appState.present(R.string.profile_follow_failed)
        follow.failure = appState.toast
    }

    /** The follow whose write is still out on the current runtime. */
    private fun sendingNow(
        account: String,
        hex: String,
    ): ProfileFollow? {
        val current = sending[account to hex] ?: return null
        return current.follow.takeIf { appState.ownsHostPerformanceRuntimeOwner(current.runtime) }
    }
}
