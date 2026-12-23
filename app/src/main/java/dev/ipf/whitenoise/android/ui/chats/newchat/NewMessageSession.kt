package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Fences process-owned mutations from a dismissed or replaced recipient screen. Showing results and opening a chat
 * need the screen ([isCurrent]); a running creation needs only its account and runtime ([ownsCreation]).
 */
internal class NewMessageSession(
    private val friends: MutableState<Boolean> = mutableStateOf(false),
    private val currentOwner: () -> Boolean,
) {
    private var active = true
    private val page = StalenessGuard()

    /** Back invalidates pending profile lookups immediately, even if Friends reopens before they finish. */
    var friendsOpen: Boolean
        get() = friends.value
        set(open) {
            if (friends.value != open) page.advance()
            friends.value = open
        }

    /** Bind row actions to the visit that displayed them. */
    fun capturePage(): () -> Boolean {
        val visit = page.capture()
        return { page.isCurrent(visit) }
    }

    /** Closes Friends on White Noise and returns true, or returns false when New message itself is shown. */
    fun closeFriends(): Boolean = friendsOpen.also { friendsOpen = false }

    /** Whether a chat started now may still open later: not once the user left the page they started it from. */
    fun captureOpening(): () -> Boolean {
        val onPage = capturePage()
        return { isCurrent() && onPage() }
    }

    /** Reads the live account, including changes before Compose disposes the old screen. */
    fun isCurrent(): Boolean = active && currentOwner()

    /** True while the account and runtime that started a creation may still finish it, also after the user left. */
    val ownsCreation: Boolean get() = currentOwner()

    /** Stops a creation's next stage once another account or runtime took over. */
    fun ensureOwnsCreation() {
        if (!ownsCreation) throw CancellationException("Chat creation owner was replaced")
    }

    /** Runs one stage of a creation, which leaving the screen does not stop but an account change does. */
    suspend fun <T> creationValue(load: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        ensureOwnsCreation()
        val value = load()
        currentCoroutineContext().ensureActive()
        ensureOwnsCreation()
        return value
    }

    /** Ends the screen's right to act or open a chat. A creation it started continues for its account. */
    fun dispose() {
        active = false
    }

    /** Stops the next stage before it can resolve a different account's native owner. */
    fun ensureCurrent() {
        if (!isCurrent()) throw CancellationException("Recipient screen was replaced")
    }

    /** Rejects non-cooperative late values as well as operations that have not started yet. */
    suspend fun <T> currentValue(load: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        ensureCurrent()
        val value = load()
        currentCoroutineContext().ensureActive()
        ensureCurrent()
        return value
    }
}
