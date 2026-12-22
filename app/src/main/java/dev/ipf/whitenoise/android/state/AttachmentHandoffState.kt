@file:Suppress("MatchingDeclarationName") // Runtime bridge and AppState extension live in one topic file.

package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.Intent
import dev.ipf.whitenoise.android.media.AttachmentHandoffRegistry
import dev.ipf.whitenoise.android.media.attachmentHandoffAccountsRoot
import dev.ipf.whitenoise.android.media.attachmentHandoffAuthority
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Process-level bridge so platform-only erase entry points ([clearAndroidAppData]) can revoke active handoff URI
 * grants and release active native leases before storage clear without requiring a [WhiteNoiseAppState] reference.
 */
internal object AttachmentHandoffRuntime {
    private val activeCoordinator = AtomicReference<AttachmentHandoffCoordinator?>(null)

    /** Attaches [coordinator] as the active process-level handoff owner. */
    fun attach(coordinator: AttachmentHandoffCoordinator) {
        activeCoordinator.set(coordinator)
    }

    /** Detaches [coordinator] if still attached; intended for tests. */
    internal fun detachForTesting(coordinator: AttachmentHandoffCoordinator? = null) {
        if (coordinator == null) {
            activeCoordinator.set(null)
        } else {
            activeCoordinator.compareAndSet(coordinator, null)
        }
    }

    /** Revokes every active handoff URI grant and releases every live lease before Erase All App Data. */
    suspend fun retireAll(context: Context): Boolean {
        val coordinator = activeCoordinator.get()
        if (coordinator != null) {
            return coordinator.retireAllAndAwait()
        }
        val entries = AttachmentHandoffRegistry.shared.unregisterAll()
        var allRevoked = true
        entries.forEach { entry ->
            val ok =
                runCatching {
                    context.revokeUriPermission(entry.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }.isSuccess
            if (!ok) allRevoked = false
        }
        return allRevoked
    }
}

private val appStateHandoffCoordinators = WeakHashMap<WhiteNoiseAppState, AttachmentHandoffCoordinator>()

/** Lazily-created app-owned [AttachmentHandoffCoordinator] backed by MDK's handoff lease FFI. */
internal val WhiteNoiseAppState.attachmentHandoffs: AttachmentHandoffCoordinator
    get() =
        synchronized(appStateHandoffCoordinators) {
            appStateHandoffCoordinators.getOrPut(this) { createAttachmentHandoffCoordinator() }
        }

/** Replaces [attachmentHandoffs] for tests so sign-out/wipe flows can inject fake gateways. */
internal fun WhiteNoiseAppState.installAttachmentHandoffsForTesting(coordinator: AttachmentHandoffCoordinator) {
    synchronized(appStateHandoffCoordinators) {
        appStateHandoffCoordinators[this] = coordinator
    }
}

/** Builds the app-owned [AttachmentHandoffCoordinator] backed by MDK's handoff lease FFI. */
internal fun WhiteNoiseAppState.createAttachmentHandoffCoordinator(): AttachmentHandoffCoordinator =
    AttachmentHandoffCoordinator(
        authority = attachmentHandoffAuthority(appContext),
        gateway = attachmentHandoffGateway(),
        revokeGrant = { uri ->
            appContext.revokeUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        },
        allowedRoot = { attachmentHandoffAccountsRoot(appContext) },
    ).also(AttachmentHandoffRuntime::attach)
