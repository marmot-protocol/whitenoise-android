package dev.ipf.whitenoise.android.core

import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Whether a picture's host may be contacted right now (#6279). A download asks when its turn comes, which can be long
 * after the screen asked for it, so an answer reads the app's current state from any thread. It is separate from what
 * a place draws: a picture that is already shown stays while the answer is only no for a moment.
 */
fun interface PicturePermission {
    /** Whether a picture of [owner] may be requested, or of the chat itself when it is nobody's profile picture. */
    fun allows(owner: String?): Boolean
}

/** This permission for the pictures of one [owner]. */
internal fun PicturePermission.forOwner(owner: String?): () -> Boolean = { allows(owner) }

/**
 * Runs [load] with [permission], which it passes to the loader. When the picture was turned down, because the
 * permission ended while it waited, this waits until the picture may be requested again and loads it then, so a leave
 * that fails does not leave a gap where a picture belongs. A null [permission] may have the picture at any time.
 */
internal suspend fun <T : Any> loadWhenAllowed(
    permission: (() -> Boolean)?,
    load: suspend (allowRemoteFetch: (() -> Boolean)?) -> T?,
): T? {
    if (permission == null) return load(null)
    while (true) {
        val refused = AtomicBoolean(false)
        val loaded = load { permission().also { allowed -> if (!allowed) refused.set(true) } }
        if (loaded != null || !refused.get()) return loaded
        snapshotFlow { permission() }.first { it }
    }
}
