package dev.ipf.whitenoise.android.ui.settings

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

private const val MILLIS_PER_SECOND = 1000L

/**
 * Creates a throwaway chat, sends the diagnostics ping to it, archives it and returns its id. Once started this
 * finishes even if the caller is cancelled, and a failed [send] still archives, so neither leaves the chat in the
 * chat list. When both fail, the [send] failure is the one thrown.
 */
@Suppress("SuspendFunSwallowedCancellation") // Every failure, cancellation too, is rethrown once the chat is archived.
internal suspend fun pingThroughThrowawayChat(
    create: suspend () -> String,
    send: suspend (String) -> Unit,
    archive: suspend (String) -> Unit,
): String =
    withContext(NonCancellable) {
        val chat = create()
        val sent = runCatching { send(chat) }
        val archived = runCatching { archive(chat) }
        sent.getOrThrow()
        archived.getOrThrow()
        chat
    }

/** The current time in whole seconds, as the ping's chat name and text show it. */
internal fun pingSeconds(): Long = System.currentTimeMillis() / MILLIS_PER_SECOND
