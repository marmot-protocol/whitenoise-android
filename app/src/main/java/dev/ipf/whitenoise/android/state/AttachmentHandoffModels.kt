@file:Suppress("MatchingDeclarationName") // Request models, handles, and internal fences for MDK handoffs.

package dev.ipf.whitenoise.android.state

import android.net.Uri
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.whitenoise.android.media.AttachmentCachePublication
import dev.ipf.whitenoise.android.media.RegisteredAttachmentHandoff
import dev.ipf.whitenoise.android.media.exportMime
import kotlinx.coroutines.Job
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal const val DEFAULT_MAX_DISPATCHED_HANDOFF_BYTES: Long = 512L * 1024L * 1024L
internal const val DEFAULT_MAX_DISPATCHED_HANDOFF_LEASES: Int = 64
internal const val MAX_COORDINATOR_REMOVAL_FENCES = 512
internal const val MAX_COORDINATOR_REBINDS = 256
private const val VCARD_HANDOFF_MIME = "text/vcard"

/** Mutable tracking record for one active handoff handle, opened when [removalGeneration] was the latest removal. */
internal data class TrackedHandoff(
    var entry: RegisteredAttachmentHandoff,
    val removalGeneration: Long,
    var dispatched: Boolean = false,
    var dispatchSeq: Long = 0L,
)

/** Active in-flight copy control and settlement job tracked for cancellation, rebind, and retirement awaits. */
internal class InFlightHandoffControl(
    val accountRef: String,
    val groupIdHex: String?,
    messageIdHex: String?,
    sourceMessageIdHex: String?,
    ciphertextSha256: String?,
    val attachmentIndex: Int,
    private val control: HandoffTransferControl,
) {
    private val controlLock = Any()

    @Volatile
    private var closed = false

    val cancelRequested = AtomicBoolean(false)

    @Volatile
    var messageIdHex: String? = messageIdHex

    @Volatile
    var sourceMessageIdHex: String? = sourceMessageIdHex

    @Volatile
    var ciphertextSha256: String? = ciphertextSha256

    @Volatile
    var rebound: Boolean = false

    @Volatile
    var job: Job? = null

    @Volatile
    var terminalReleaseLeaseId: String? = null

    @Volatile
    var terminalReleaseFailure: Throwable? = null

    /** Signals native cancellation at most once, skipping the FFI call if [close] has already started. */
    fun cancel() {
        val firstCancel = cancelRequested.compareAndSet(false, true)
        if (!firstCancel) return
        synchronized(controlLock) {
            if (!closed) runCatching { control.cancel() }
        }
    }

    /** Closes the wrapped native control once; subsequent [cancel] calls still latch without invoking FFI. */
    fun close() {
        synchronized(controlLock) {
            if (closed) return
            closed = true
            runCatching { control.close() }
        }
    }

    /** Captures this acquisition's current account, group, and message identity for pending release retries. */
    fun releaseIdentity(): HandoffReleaseIdentity =
        HandoffReleaseIdentity(
            accountRef = accountRef,
            groupIdHex = groupIdHex,
            attachmentIndex = attachmentIndex,
            messageIdHex = messageIdHex,
            sourceMessageIdHex = sourceMessageIdHex,
            ciphertextSha256 = ciphertextSha256,
        )
}

/** Ownership, group, and message identity retained through async release and pending retry queues. */
internal data class HandoffReleaseIdentity(
    val accountRef: String,
    val groupIdHex: String? = null,
    val attachmentIndex: Int = -1,
    val messageIdHex: String? = null,
    val sourceMessageIdHex: String? = null,
    val ciphertextSha256: String? = null,
) {
    /** True when this identity matches [account] and [normalizedGroupId]. */
    fun matchesGroup(
        account: String,
        normalizedGroupId: String,
    ): Boolean = accountRef == account && groupIdHex?.trim()?.equals(normalizedGroupId, ignoreCase = true) == true

    /** True when this identity matches [account] and any removed message ID or ciphertext hash. */
    fun matchesMessage(
        account: String,
        removedIds: Set<String>,
        removedHashes: Set<String>,
    ): Boolean =
        accountRef == account &&
            matchesRemovedHandoffTarget(messageIdHex, sourceMessageIdHex, ciphertextSha256, removedIds, removedHashes)

    /** Returns an updated identity when [tempKey] matches message or source ID, or null if unchanged. */
    fun reboundOrNull(
        tempKey: String,
        confirmed: String,
        hashes: List<String>,
    ): HandoffReleaseIdentity? {
        val matchMsg = messageIdHex?.equals(tempKey, ignoreCase = true) == true
        val matchSrc = sourceMessageIdHex?.equals(tempKey, ignoreCase = true) == true
        if (!matchMsg && !matchSrc) return null
        return copy(
            messageIdHex = if (matchMsg) confirmed else messageIdHex,
            sourceMessageIdHex = if (matchSrc) confirmed else sourceMessageIdHex,
            ciphertextSha256 = ciphertextSha256 ?: hashes.getOrNull(attachmentIndex) ?: hashes.singleOrNull(),
        )
    }
}

/** In-flight asynchronous grant revocation and lease release tracked for awaited retirement. */
internal class TrackedAsyncRelease(
    val leaseId: String,
    val uri: Uri,
    identity: HandoffReleaseIdentity,
) {
    @Volatile
    var identity: HandoffReleaseIdentity = identity

    val accountRef: String get() = identity.accountRef

    @Volatile
    var job: Job? = null

    @Volatile
    var terminalRevokeFailure: Throwable? = null

    @Volatile
    var terminalFailure: Throwable? = null
}

/** Aggregated outcome of joining settling opens and async releases during an awaited retirement. */
internal data class SettlingWorkResult(
    val allSucceeded: Boolean,
    val attemptedLeases: Set<String>,
    val attemptedUris: Set<Uri>,
)

/** Coordinator-owned removal fence entry preventing in-flight opens from escaping [retireMessages]. */
internal data class RemovedHandoffFence(
    val generation: Long,
    val accountRef: String,
    val removedIds: Set<String>,
    val removedHashes: Set<String>,
)

/** Coordinator-owned group removal fence preventing in-flight opens from escaping [retireGroupAndAwait]. */
internal data class RemovedGroupHandoffFence(
    val generation: Long,
    val accountRef: String,
    val groupIdHex: String,
)

/** Bounded in-memory record of a pending-to-confirmed message ID rebind for in-flight opens. */
internal data class ReboundHandoffTarget(
    val confirmedMessageIdHex: String,
    val ciphertextSha256ByIndex: List<String>,
)

/** Normalized inputs describing one message or draft handoff acquisition before fence capture. */
internal data class HandoffAcquisitionSpec(
    val accountRef: String,
    val groupIdHex: String? = null,
    val messageIdHex: String? = null,
    val sourceMessageIdHex: String? = null,
    val ciphertextSha256: String? = null,
    val attachmentIndex: Int = -1,
    val messageFenceGeneration: Long? = null,
    val mimeTypeOverride: String? = null,
    val isStillWanted: () -> Boolean = { true },
)

/** Captured ownership and removal fences evaluated before and after a shielded native open. */
internal data class AcquisitionContext(
    val accountRef: String,
    val groupIdHex: String?,
    val messageIdHex: String?,
    val sourceMessageIdHex: String?,
    val ciphertextSha256: String?,
    val attachmentIndex: Int,
    val messageFenceGeneration: Long?,
    val mimeTypeOverride: String?,
    val coordinatorRemovalGeneration: Long,
    val accountGeneration: Long,
    val globalGeneration: Long,
    val isStillWanted: () -> Boolean,
)

/** Resolves the provider-served MIME type, allowing `text/vcard` only for verified plain-text documents. */
internal fun resolveHandoffServedMime(
    verification: AttachmentVerificationFfi,
    mimeTypeOverride: String?,
): String {
    val normalizedOverride = mimeTypeOverride?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
    val vcardAllowed =
        normalizedOverride == VCARD_HANDOFF_MIME &&
            verification.kind == AttachmentKindFfi.PLAIN_TEXT &&
            verification.openClass == AttachmentOpenClassFfi.DOCUMENT
    return if (vcardAllowed) VCARD_HANDOFF_MIME else verification.exportMime
}

/** True when this handoff belongs to [accountRef] and matches a removed/expired target set. */
internal fun RegisteredAttachmentHandoff.isRemovedFrom(
    accountRef: String,
    removedIds: Set<String>,
    removedHashes: Set<String>,
): Boolean =
    this.accountRef == accountRef &&
        matchesRemovedHandoffTarget(messageIdHex, sourceMessageIdHex, ciphertextSha256, removedIds, removedHashes)

/** True when any recorded message ID or ciphertext hash matches a removed/expired target set. */
internal fun matchesRemovedHandoffTarget(
    messageIdHex: String?,
    sourceMessageIdHex: String?,
    ciphertextSha256: String?,
    removedIds: Set<String>,
    removedHashes: Set<String>,
): Boolean {
    val msg = messageIdHex?.trim()?.lowercase(Locale.ROOT)
    val src = sourceMessageIdHex?.trim()?.lowercase(Locale.ROOT)
    val hash = ciphertextSha256?.trim()?.lowercase(Locale.ROOT)
    return (msg != null && msg in removedIds) ||
        (src != null && src in removedIds) ||
        (hash != null && hash in removedHashes)
}

/** Verifies [AttachmentCachePublication]'s message fences remain current for the resolved target identity. */
internal fun isPublicationFenceCurrent(
    context: AcquisitionContext,
    messageIdHex: String?,
    sourceMessageIdHex: String?,
    ciphertextSha256: String?,
    rebound: Boolean,
): Boolean {
    val fence = context.messageFenceGeneration
    val fenceOk =
        fence == null ||
            (
                AttachmentCachePublication.isMessageFenceCurrent(fence, messageIdHex, ciphertextSha256) &&
                    (
                        sourceMessageIdHex == null ||
                            AttachmentCachePublication.isMessageFenceCurrent(
                                fence,
                                sourceMessageIdHex,
                                ciphertextSha256,
                            )
                    )
            )
    val reboundRemoved =
        rebound &&
            (
                (
                    messageIdHex != null &&
                        AttachmentCachePublication.hasExactMessageRemoval(messageIdHex, ciphertextSha256)
                ) ||
                    (
                        sourceMessageIdHex != null &&
                            AttachmentCachePublication.hasExactMessageRemoval(sourceMessageIdHex, ciphertextSha256)
                    )
            )
    return fenceOk && !reboundRemoved
}

/** Request metadata for acquiring one message attachment handoff lease. */
internal data class MessageHandoffRequest(
    val accountRef: String,
    val groupIdHex: String,
    val target: NativeAttachmentTarget,
    val ciphertextSha256: String? = null,
    val messageFenceGeneration: Long = AttachmentCachePublication.captureMessageFence(),
    val mimeTypeOverride: String? = null,
    val isStillWanted: () -> Boolean = { true },
)

/** Request metadata for acquiring one composer draft attachment handoff lease. */
internal data class DraftHandoffRequest(
    val accountRef: String,
    val revision: MessageDraftRevisionFfi,
    val attachmentId: String,
    val groupIdHex: String? = null,
    val isStillWanted: () -> Boolean = { true },
)

/** Live handle for an acquired MDK attachment handoff registered with [AttachmentHandoffRegistry]. */
internal class OwnedAttachmentHandoff internal constructor(
    private val coordinator: AttachmentHandoffCoordinator,
    val entry: RegisteredAttachmentHandoff,
) {
    val token: String get() = entry.token
    val uri: Uri get() = entry.uri
    val file: File get() = entry.canonicalFile
    val leaseId: String get() = entry.leaseId
    val accountRef: String get() = entry.accountRef
    val byteCount: Long get() = entry.byteCount
    val displayName: String get() = entry.displayName
    val verifiedMime: String get() = entry.verifiedMime
    val declaredMediaType: String get() = entry.declaredMediaType
    val verification: AttachmentVerificationFfi get() = entry.verification

    /** True while this handle's token remains active in the provider registry. */
    fun isActive(): Boolean = coordinator.isHandleActive(token)

    /** Transfers ownership to the coordinator's bounded dispatched table after external launch succeeds. */
    fun markDispatched() = coordinator.markDispatchedBatch(listOf(this))

    /** Transfers an entire multi-attachment batch to the dispatched table atomically. */
    fun markDispatchedWith(batch: Collection<OwnedAttachmentHandoff>) = coordinator.markDispatchedBatch(batch)

    /** Releases this lease only if it was never dispatched; a guaranteed no-op once [markDispatched] ran. */
    fun releaseIfUndispatched() = coordinator.releaseUndispatched(this)
}
