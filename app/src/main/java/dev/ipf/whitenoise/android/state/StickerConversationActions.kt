package dev.ipf.whitenoise.android.state

import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.marmotkit.StickerFfi
import dev.ipf.marmotkit.StickerRefFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.DisplayBitmaps
import dev.ipf.whitenoise.android.media.MediaPipeline
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import dev.ipf.whitenoise.android.ui.conversation.stickers.StickerMetrics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import java.util.UUID

// About 100 decoded stickers, so scrolling a large pack doesn't evict and re-download what was just shown. One budget
// covers every signed-in account (StickerImages); memory pressure still trims it.
private const val STICKER_IMAGE_CACHE_BYTES = 64L * 1024L * 1024L
private const val STICKER_PACK_LIST_LIMIT = 100u

/**
 * One account's sticker packs and decoded sticker images, shared by all of its conversations so a chat opens with
 * the installed list already read and its stickers already decoded. Main-confined; [close] cancels its downloads.
 */
internal class AccountStickers(
    val account: String?,
    appState: WhiteNoiseAppState,
    private val images: StickerImages<ImageBitmap>,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** The account's packs, read and changed through MDK off the main thread. */
    val library: StickerLibrary = stickerLibraryFor(appState, account)

    /** Sticker images fetched and verified by MDK, decoded with the account's other public images. */
    val assets: StickerAssetCache<ImageBitmap> = stickerAssetCacheFor(appState, account, scope, images)

    /** Cancels this account's sticker downloads once the account is removed. */
    fun close() = scope.cancel()
}

/** Binds the sticker library to [accountRef]'s MDK calls, run off the main thread. */
private fun stickerLibraryFor(
    appState: WhiteNoiseAppState,
    accountRef: String?,
): StickerLibrary {
    fun account() = checkNotNull(accountRef)
    return StickerLibrary(
        packs = { installedOnly, search ->
            appState.marmotIo { stickerPacks(account(), installedOnly, search, STICKER_PACK_LIST_LIMIT) }
        },
        syncPacks = { appState.marmotTransfer { syncStickerPacks(account()) } },
        fetchPack = { input -> appState.marmotTransfer { fetchStickerPack(account(), input) } },
        installPack = { input -> appState.marmotTransfer { installStickerPack(account(), input) } },
        uninstallPack = { input -> appState.marmotTransfer { uninstallStickerPack(account(), input) } },
        packShareLink = { coordinate -> appState.marmotIo { stickerPackShareLink(account(), coordinate) } },
    )
}

/**
 * Sticker bytes come from a URL the pack's public author chose, and the pack is a public event anyone can fetch, so
 * they decode in the account's [MediaTrustDomain.PublicProfiles] worker, never a conversation's. Failure logs
 * distinguish native fetch rejection from decoder refusal using fixed categories and exception class names only.
 */
private fun stickerAssetCacheFor(
    appState: WhiteNoiseAppState,
    accountRef: String?,
    scope: CoroutineScope,
    images: StickerImages<ImageBitmap>,
): StickerAssetCache<ImageBitmap> {
    val domain = MediaTrustDomain.publicProfiles(accountRef)
    return StickerAssetCache(
        scope = scope,
        load = { key ->
            val account = accountRef ?: return@StickerAssetCache null
            val asset =
                runCatchingCancellable {
                    appState.marmotTransfer { fetchStickerAsset(account, key.ref) }
                }.onFailure { failure ->
                    Log.w("StickerAssetCache", "sticker_fetch_failed type=${failure.javaClass.simpleName}")
                }.getOrThrow()
            val bitmap =
                withContext(Dispatchers.IO) {
                    MediaPipeline
                        .decodeSampledBitmap(asset.bytes, StickerMetrics.DECODE_EDGE_PX, domain = domain)
                        ?.let(DisplayBitmaps::toHardwareForDisplay)
                }
            if (bitmap == null) Log.w("StickerAssetCache", "sticker_decode_failed")
            bitmap?.let { LoadedSticker(it.asImageBitmap(), asset.sticker) }
        },
        images = images,
        account = accountRef,
    )
}

/**
 * Every account's sticker packs and images. Each account keeps its packs until it is removed, so a conversation of
 * another account never holds released stickers, while all of their decoded images share one budget: a signed-in
 * account that is not in use cannot hold a full cache of its own. Main-confined.
 */
internal class AccountStickerRegistry(
    private val appState: WhiteNoiseAppState,
) {
    private val accounts = HashMap<String?, AccountStickers>()
    private val images =
        StickerImages<ImageBitmap>(STICKER_IMAGE_CACHE_BYTES) { DisplayBitmaps.byteCount(it.asAndroidBitmap()) }

    fun forAccount(account: String?) = accounts.getOrPut(account) { AccountStickers(account, appState, images) }

    /** Drops [account]'s sticker state, cancels its downloads and releases its images after the account is removed. */
    fun forget(account: String) {
        accounts.remove(account)?.close()
        images.forget(account)
    }

    /** Releases decoded images down to [trim]'s share of the shared budget; shown stickers keep their bitmaps. */
    fun trimMemory(trim: PresentationMemoryTrim) = images.trimMemory(trim)
}

/**
 * Sends [sticker] into this conversation through MDK, as a reply to [reply]'s message when one is
 * selected. A reply to a message that hasn't been sent yet gets the same notice as a text reply. The sticker is in
 * the chat as Pending at once, also while another action holds the group's commit lock, and MDK's own row replaces
 * it by its client token. The reply leaves the composer with the sticker, and comes back if the send fails and no
 * other reply was picked since. MDK owns delivery after durable admission, so a failure from then on, or one that
 * leaves the delivery unknown, keeps the row Pending as for text. Cancellation propagates; any other failure removes
 * the row and is shown.
 */
@Suppress(
    "TooGenericExceptionCaught",
    "SuspendFunSwallowedCancellation", // Settles the pending row before rethrowing cancellation.
)
internal suspend fun ConversationController.sendSticker(
    sticker: StickerFfi,
    reply: ReplySnapshot,
): Boolean {
    val account = boundAccountRef?.takeIf { canSendWithSeededMembership } ?: return false
    val replyTarget = replyTargetForSend(reply.targetMessageIdHex).getOrElse { return false }
    val token = UUID.randomUUID().toString()
    val ref = StickerKey.from(sticker).ref
    val record = optimisticTextRecord(token, "", replyTarget, nowSeconds()).copy(sticker = ref)
    val order = insertPendingRow(record)
    optimisticSendPhases["msg:$token"] = OptimisticSendPhase.WAITING
    val selected = replyingTo
    clearSentReply(reply)
    val clearedVersion = replySelectionVersion
    val restoreReply = { if (replySelectionVersion == clearedVersion) replyingTo = selected }
    publishTimelineFromIndexes()
    return try {
        val summary = admitSticker(account, token, ref, replyTarget?.let(::replyMessageTags).orEmpty())
        val settled = settleAcceptedTextSend(summary, "msg:$token", token, record, order)
        if (!settled.acceptedPending) optimisticSendPhases.remove("msg:$token")
        true
    } catch (cancelled: CancellationException) {
        if (!stickerMayBeDelivered(token, cancelled)) {
            discardOptimisticSend("msg:$token", token, OptimisticSendDiscard.ABANDONED)
            restoreReply()
        }
        throw cancelled
    } catch (_: OptimisticSendCancelledException) {
        discardCancelledSendAttempt("msg:$token", token)
        false
    } catch (throwable: Throwable) {
        val mayBeDelivered = stickerMayBeDelivered(token, throwable)
        if (!mayBeDelivered) {
            discardOptimisticSend("msg:$token", token, OptimisticSendDiscard.ABANDONED)
            restoreReply()
            val detail = stickerFailureDetail(throwable)
            appState.presentFailure(R.string.sticker_send_failed, "STICKER_SEND", throwable, detail)
        }
        mayBeDelivered
    }
}

/**
 * Whether the sticker behind [token] may reach the group despite [failure], because MDK holds it or a relay may have
 * it. Its row then stays Pending until MDK's own row settles it; sending again could show the sticker twice.
 */
private fun ConversationController.stickerMayBeDelivered(
    token: String,
    failure: Throwable,
): Boolean {
    if (isAmbiguousRelayDeliveryError(failure)) markTextDeliveryUncertain("msg:$token", token, trace = null)
    val kept = optimisticSendIsMdkOwnedOrUnknown("msg:$token")
    if (kept) publishTimelineFromIndexes()
    return kept
}

/**
 * Hands the sticker to MDK once the group's commit lock is free, unless the user deleted it while it waited. When that
 * fails or is cancelled, MDK is asked whether it took the sticker before the answer was lost. The lock is still held
 * then, so a delete waits for the answer and cannot take back a sticker that goes out.
 */
@Suppress(
    "TooGenericExceptionCaught",
    "SuspendFunSwallowedCancellation", // Every failure, cancellation too, is rethrown once MDK has answered.
)
private suspend fun ConversationController.admitSticker(
    account: String,
    token: String,
    ref: StickerRefFfi,
    tags: List<List<String>>,
): SendSummaryFfi {
    val groupId = group.groupIdHex
    return appState.withGroupCommitLock(account, groupId) {
        requireOptimisticSendNotCancelled("msg:$token")
        check(canSendWithSeededMembership)
        optimisticSendPhases["msg:$token"] = OptimisticSendPhase.PRE_ACCEPTANCE
        try {
            appState
                .marmotIo {
                    admitLocalSend(account, groupId, token, probeExistingAdmission = false) {
                        submitTaggedSticker(account, groupId, ref, tags, token)
                    }
                }.also { recordOptimisticSendAcceptance("msg:$token", it) }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                runCatchingCancellable { appState.marmotIo { recoveredLocalSend(account, groupId, token) } }
                    .getOrNull()
                    ?.let { recordOptimisticSendAcceptance("msg:$token", it) }
            }
            throw failure
        }
    }
}

/** The user-facing reason a sticker or pack operation failed. */
internal fun stickerFailureDetail(throwable: Throwable): AppText =
    AppText.Resource(
        when (throwable) {
            is MarmotKitException.InvalidSticker -> R.string.sticker_error_invalid
            is MarmotKitException.StickerNotFound -> R.string.sticker_error_not_found
            is MarmotKitException.StickerNetwork -> R.string.sticker_error_network
            is MarmotKitException.StickerImport,
            is MarmotKitException.StickerImportUnsupported,
            -> R.string.sticker_error_import
            else -> R.string.error_try_again
        },
    )
