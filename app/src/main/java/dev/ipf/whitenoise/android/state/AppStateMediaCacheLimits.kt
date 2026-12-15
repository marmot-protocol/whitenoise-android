package dev.ipf.whitenoise.android.state

import android.app.ActivityManager
import android.content.Context
import dev.ipf.marmotkit.Nip46PermissionsFfi
import dev.ipf.whitenoise.android.media.ByteSizeLruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// 24 MiB cap on decrypted attachment bytes resident in memory — roughly ten
// 1920px JPEGs. Persists across conversation re-entry while the UI is shown.
// Every memory trim, including UI_HIDDEN, empties it: bubbles draw from decoded
// thumbnails, and a later read comes back from the encrypted disk cache or
// MarmotKit's retained copy.
internal const val MEDIA_PLAINTEXT_CACHE_MAX_BYTES: Long = 24L * 1024L * 1024L

// Admit ordinary photos while keeping large documents on the file-lease path.
internal const val MEDIA_PLAINTEXT_CACHE_MAX_ENTRY_BYTES: Long = 8L * 1024L * 1024L

// Decoded thumbnails (sampled to <=1280px): the floor keeps visible bubbles spinner-free on a low-memory device, the
// ceiling bounds what a long photo chat keeps decoded while it is scrolled back through. An entry evicted past the
// ceiling reloads from its persisted display thumbnail when one was written and is still kept; otherwise the row shows
// its placeholder, and the original decodes in the isolated worker when its bytes are available and materialization is
// allowed.
internal const val MEDIA_THUMBNAIL_CACHE_MIN_BYTES: Long = 48L * 1024L * 1024L
internal const val MEDIA_THUMBNAIL_CACHE_MAX_BYTES: Long = 96L * 1024L * 1024L
private const val MEDIA_THUMBNAIL_CACHE_MEMORY_SHARE = 16L

@Volatile private var mediaThumbnailCacheBytes = 0L

/**
 * The decoded-thumbnail budget for this device, read once: a sixteenth of its RAM within the floor and ceiling, and the
 * floor on a low-RAM device. [mediaThumbnailTrimTargetBytes] limits what survives once the UI is hidden.
 */
private fun mediaThumbnailCacheMaxBytes(context: Context): Long =
    mediaThumbnailCacheBytes.takeIf { it > 0L } ?: run {
        val manager = context.getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo().also { manager?.getMemoryInfo(it) }
        mediaThumbnailCacheBudget(memory.totalMem, manager?.isLowRamDevice != false).also {
            mediaThumbnailCacheBytes = it
        }
    }

/** Probes RAM away from the UI and applies the budget on the cache's owning dispatcher. */
internal suspend fun loadMediaThumbnailCacheBudget(
    context: Context,
    cache: ByteSizeLruCache<*, *>,
) {
    val budget = withContext(Dispatchers.IO) { mediaThumbnailCacheMaxBytes(context) }
    cache.increaseCapacity(budget, budget)
}

/**
 * The thumbnail bytes a memory trim keeps. Hiding the UI keeps half the floor, the warm share of the former fixed
 * budget, and a background trim keeps none. The RAM-scaled share is therefore held only while the app is visible: a
 * process kept alive by its connection service may get only the UI-hidden trim, so halving the larger budget would
 * keep up to 48 MiB of thumbnails in the background.
 */
internal fun mediaThumbnailTrimTargetBytes(trim: dev.ipf.whitenoise.android.media.PresentationMemoryTrim): Long =
    trim.targetBytes(MEDIA_THUMBNAIL_CACHE_MIN_BYTES)

/** A sixteenth of [totalMemoryBytes] within the thumbnail floor and ceiling; a low-RAM device keeps the floor. */
internal fun mediaThumbnailCacheBudget(
    totalMemoryBytes: Long,
    lowRam: Boolean,
): Long =
    if (lowRam) {
        MEDIA_THUMBNAIL_CACHE_MIN_BYTES
    } else {
        (totalMemoryBytes / MEDIA_THUMBNAIL_CACHE_MEMORY_SHARE)
            .coerceIn(MEDIA_THUMBNAIL_CACHE_MIN_BYTES, MEDIA_THUMBNAIL_CACHE_MAX_BYTES)
    }

// ~256 MiB of persistent decrypted media on disk. OS may trim it earlier under
// device-wide cache pressure.
internal const val DISK_MEDIA_CACHE_MAX_BYTES: Long = 256L * 1024L * 1024L

// Match MDK's encrypted receive ceiling. L1 stays capped at 24 MiB so large
// documents remain durable without staying on the JVM heap after an open.
internal const val DISK_MEDIA_CACHE_MAX_ENTRY_BYTES: Long = 64L * 1024L * 1024L

/**
 * 32 MiB ceiling on the plaintext a presentation read may hold on the JVM heap: an image bubble, an album tile,
 * inline emoji artwork or a full-screen viewer page. It is the same figure as the sender cap
 * [ConversationController.MEDIA_RETAINED_MAX_BYTES], so every image this client can send can also be previewed. It
 * sits above [MEDIA_PLAINTEXT_CACHE_MAX_ENTRY_BYTES] (8 MiB), so an image too large for the L1 cache is still shown
 * from its file lease, and below MDK's 64 MiB default automatic transfer limit ([DISK_MEDIA_CACHE_MAX_ENTRY_BYTES]),
 * which bounds transport and disk rather than decoded heap. A verified image above this ceiling stays on disk and is
 * presented as too large to preview, while explicit Save and Share stream the whole file instead of reading it.
 */
internal const val ATTACHMENT_PRESENTATION_MAX_BYTES: Long = ConversationController.MEDIA_RETAINED_MAX_BYTES

/** How often the watcher re-reads MDK's local remote-signer status; the read does no network work. */
private const val REMOTE_SIGNER_STATUS_INTERVAL_MS = 2_000L

/**
 * Reconnects [accountIdHex]'s signer in the background; the watcher shows the outcome. An account whose session
 * could not be resumed tries MDK's resume again first.
 */
internal fun WhiteNoiseAppState.reconnectRemoteSigner(accountIdHex: String) {
    val runtime = marmotOrNull() ?: return
    launchMutation {
        if (marmotOrNull() !== runtime) return@launchMutation
        if (remoteSigners.session(runtime, accountIdHex) == null) {
            resumeRemoteSigner(runtime, accountRefFor(accountIdHex), accountIdHex)
        }
        if (marmotOrNull() !== runtime) return@launchMutation
        val session = remoteSigners.session(runtime, accountIdHex) ?: return@launchMutation
        runCatchingCancellable { session.connect() }
            .onFailure { appStateDebug { "remote signer reconnect failed: ${it.readableMessage()}" } }
        remoteSigners.refresh()
        watchRemoteSigners()
    }
}

/** Approves the exact reviewed grant set for [accountIdHex], then reconnects so signing resumes. */
internal suspend fun WhiteNoiseAppState.approveRemoteSignerPermissions(
    accountIdHex: String,
    reviewed: Nip46PermissionsFfi,
) {
    val session = remoteSigners.session(accountIdHex) ?: return
    try {
        session.approvePermissions(reviewed.version, reviewed.grants)
        session.connect()
    } finally {
        remoteSigners.refresh()
    }
}

/** Records the grant snapshot the user is about to review for [accountIdHex]. */
internal fun WhiteNoiseAppState.reviewRemoteSignerPermissions(accountIdHex: String): Nip46PermissionsFfi? =
    remoteSigners.session(accountIdHex)?.reviewPermissions()

/** Acknowledges the signer's browser approval for [requestId]; the signer's own reply still completes the request. */
internal fun WhiteNoiseAppState.completeRemoteSignerApproval(
    accountIdHex: String,
    requestId: String,
) {
    val session = remoteSigners.session(accountIdHex) ?: return
    runCatchingCancellable { session.completeAuth(requestId) }
        .onFailure { appStateDebug { "remote signer approval was stale: ${it.readableMessage()}" } }
    remoteSigners.refresh()
}

/**
 * Ends this device's pairing for [accountIdHex] without removing the account: MDK asks the signer to forget this
 * device and erases the local connection key. Signing stays paused until the user pairs again.
 */
internal fun WhiteNoiseAppState.disconnectRemoteSigner(accountIdHex: String) {
    val runtime = marmotOrNull() ?: return
    val session = remoteSigners.session(runtime, accountIdHex) ?: return
    launchMutation {
        runCatchingCancellable { session.logout() }
            .onFailure { appStateDebug { "remote signer logout incomplete: ${it.readableMessage()}" } }
        // MDK erased the pairing either way; dropping the handle also lets the status watcher stop.
        if (marmotOrNull() === runtime && remoteSigners.session(runtime, accountIdHex) === session) {
            remoteSigners.markWithoutSession(runtime, accountIdHex, RemoteSignerHealth.PairingEnded)
        }
    }
}

/** Keeps the account-scoped signer statuses current while any remote-signer account exists in this runtime. */
internal fun WhiteNoiseAppState.watchRemoteSigners() {
    if (remoteSigners.watcher?.isActive == true) return
    remoteSigners.watcher =
        mutationsScope.launch(Dispatchers.Default) {
            // Refresh only. Startup and session registration manage runtime ownership.
            while (isActive && remoteSigners.hasSessions) {
                // Sleeps while no screen shows a signer status; MDK's status is local, so a late read loses nothing.
                remoteSigners.observers.first { it > 0 }
                runCatchingCancellable { remoteSigners.refresh() }
                delay(REMOTE_SIGNER_STATUS_INTERVAL_MS)
            }
        }
}
