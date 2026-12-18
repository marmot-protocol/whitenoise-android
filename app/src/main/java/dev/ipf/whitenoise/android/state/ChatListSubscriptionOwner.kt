package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.Job

/** Owns paired subscription resources, independently of chat projection and actions. */
internal class ChatListSubscriptionOwner {
    val lock = Any()
    var bindJob: Job? = null
    private var active: Attempt? = null
    val windows: ChatListWindowSet? get() = synchronized(lock) { active?.windows }
    val hasChats: Boolean get() = synchronized(lock) { active?.chats != null }

    fun install(attempt: Attempt) = synchronized(lock) { active = attempt }

    fun detach(attempt: Attempt) =
        synchronized(lock) {
            if (active === attempt) active = null
        }

    /** Transfers cleanup authority without closing handles while the controller lock is held. */
    fun take(): Pair<Attempt?, Job?> =
        synchronized(lock) {
            (active to bindJob).also {
                active = null
                bindJob = null
            }
        }

    /** A captured attempt closes once even when teardown and bind-finally both retire it. */
    class Attempt {
        @Volatile var windows: ChatListWindowSet? = null
            private set

        @Volatile var chats: ChatsSubscriptionHandle? = null
            private set
        private var closed = false

        /** Attaches the opened chat-list window set, or closes it immediately if this attempt already closed. */
        @Synchronized
        fun attachWindows(stream: ChatListWindowSet): Boolean {
            if (closed) {
                closeQuietly { stream.close() }
                return false
            }
            windows = stream
            return true
        }

        /** Attaches the opened chats subscription handle, or closes it immediately if this attempt already closed. */
        @Synchronized
        fun attachChats(stream: ChatsSubscriptionHandle): Boolean {
            if (closed) {
                closeQuietly { stream.close() }
                return false
            }
            chats = stream
            return true
        }

        @Synchronized
        fun close() {
            if (closed) return
            closed = true
            closeQuietly { windows?.close() }
            closeQuietly { chats?.close() }
        }

        @Suppress("TooGenericExceptionCaught")
        private fun closeQuietly(action: () -> Unit) {
            try {
                action()
            } catch (_: Throwable) {
                // Closing a retired subscription handle is best-effort cleanup.
            }
        }
    }
}
