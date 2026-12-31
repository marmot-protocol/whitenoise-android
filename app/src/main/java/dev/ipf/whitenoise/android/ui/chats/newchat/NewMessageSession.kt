package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Fences process-owned mutations from a dismissed or replaced recipient screen. Showing results and opening a chat
 * need the screen ([isCurrent]); a running creation needs only its account and runtime ([captureCreation]).
 */
internal class NewMessageSession(
    private val friends: MutableState<Boolean> = mutableStateOf(false),
    private val currentOwner: () -> Boolean,
) {
    @Volatile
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

    /** The owner of a creation started now, for as long as no account switch began ([sameSelection]). */
    fun captureCreation(sameSelection: () -> Boolean = { true }) =
        ChatCreationOwner {
            currentOwner() && sameSelection()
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

/**
 * The account, runtime and account selection that started one direct chat. They may still finish it after the user
 * left the screen. Once any of them changed, its chat and its failure are nobody's to show.
 */
internal class ChatCreationOwner(
    private val owns: () -> Boolean,
) {
    val isCurrent: Boolean get() = owns()

    /** Runs one stage of the creation, and drops its result and its next stage once the owner was replaced. */
    suspend fun <T> value(load: suspend () -> T): T {
        ensureCurrent()
        val value = load()
        ensureCurrent()
        return value
    }

    /** Stops a cancelled creation, and one whose account, runtime or selection was replaced. */
    private suspend fun ensureCurrent() {
        currentCoroutineContext().ensureActive()
        if (!isCurrent) throw CancellationException("Chat creation owner was replaced")
    }
}
