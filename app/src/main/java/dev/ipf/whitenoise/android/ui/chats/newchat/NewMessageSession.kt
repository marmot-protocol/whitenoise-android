package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Fences process-owned mutations from a dismissed or replaced recipient screen. */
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

    /** Reads the live account, including changes before Compose disposes the old screen. */
    fun isCurrent(): Boolean = active && currentOwner()

    /** Invalidates callbacks without cancelling an already accepted native mutation. */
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
