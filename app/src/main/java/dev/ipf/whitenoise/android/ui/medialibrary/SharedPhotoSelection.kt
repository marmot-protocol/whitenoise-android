package dev.ipf.whitenoise.android.ui.medialibrary

import android.content.Context
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.whitenoise.android.media.AttachmentPlaintext
import dev.ipf.whitenoise.android.media.SharedMediaOwnership
import dev.ipf.whitenoise.android.state.OwnedAttachmentHandoff
import dev.ipf.whitenoise.android.ui.conversation.media.OutboundShareAttachment
import dev.ipf.whitenoise.android.ui.conversation.media.ShareSourceReadException
import dev.ipf.whitenoise.android.ui.conversation.media.shareAttachmentsExternally
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.io.IOException

/** A gallery slot: the message and authored attachment index a tile was selected from. */
private fun SharedMediaTile.slot() = messageIdHex to attachmentIndex

/**
 * Photos selected in one gallery for a single share, in the order they were picked. Selecting the first photo starts
 * selection mode and deselecting the last one ends it. Videos cannot be selected, and nothing is pruned when more
 * tiles load: a share checks every selected slot against the gallery when it starts and again before it launches.
 */
@Stable
internal class SharedPhotoSelection {
    private var selected by mutableStateOf<Map<Pair<String, Int>, SharedMediaTile>>(emptyMap())

    /** The selected photos, as they were when picked. */
    val photos: List<SharedMediaTile> get() = selected.values.toList()

    /** Number of selected photos. */
    val count: Int get() = selected.size

    /** Whether selection mode is on. */
    val active: Boolean get() = selected.isNotEmpty()

    /** Whether [tile]'s slot is selected. */
    fun isSelected(tile: SharedMediaTile): Boolean = tile.slot() in selected

    /** Selects or deselects a photo's slot; videos are ignored. */
    fun toggle(tile: SharedMediaTile) {
        if (tile.isVideo) return
        val slot = tile.slot()
        selected = if (slot in selected) selected - slot else selected + (slot to tile)
    }

    /** Deselects [photos], leaving the rest of the selection. */
    fun deselect(photos: Collection<SharedMediaTile>) {
        selected = selected - photos.map { it.slot() }.toSet()
    }

    /** Ends selection mode. */
    fun clear() {
        selected = emptyMap()
    }
}

/** A gallery's photo selection and the one share it may be staging. */
@Stable
internal class SharedPhotoShare {
    val selection = SharedPhotoSelection()

    private var job by mutableStateOf<Job?>(null)

    /** Whether a share of the selection is being staged. */
    val sharing: Boolean get() = job != null

    internal var start: () -> Unit = {}

    /** Ends selection mode and cancels a share still being staged, deleting its staged files. */
    fun exit() {
        job?.cancel()
        job = null
        selection.clear()
    }

    /** Records [next] as the share being staged. */
    internal fun begin(next: Job) {
        job = next
    }

    /** Forgets [finished] unless a newer share replaced it. */
    internal fun end(finished: Job?) {
        if (job === finished) job = null
    }
}

/** Top-bar Back ends selection mode first, as system Back does, and otherwise leaves the gallery. */
internal fun SharedPhotoShare.backOr(leave: () -> Unit): () -> Unit =
    {
        if (selection.active) exit() else leave()
    }

/** Returns the gallery's current tiles for the given selected photos; a photo that no longer exists is absent. */
internal typealias SelectedPhotoResolver = suspend (List<SharedMediaTile>) -> List<SharedMediaTile>

/**
 * Resolves selected photos using loaded entries whose native version is still valid, or a fresh history read during
 * refresh or after invalidation. The native version is checked after projecting the tiles. Slots MDK no longer lists
 * are absent from the result, which the availability check then reports.
 */
internal fun GroupAttachmentPager.selectedPhotoResolver(accountId: () -> String?): SelectedPhotoResolver =
    { photos ->
        val slots = photos.mapTo(mutableSetOf()) { it.messageIdHex to it.attachmentIndex.toUInt() }
        projectSlots(slots) { entries ->
            val account = accountId()
            withContext(Dispatchers.Default) { attachmentLibraryTiles(entries, account).visuals }
        }
    }

/**
 * Selected photos that no longer resolve, by slot, to the same photo in the gallery's [current] tiles: the slot is
 * gone or hidden, became a video, or now carries a different reference.
 */
internal fun unavailableSelectedPhotos(
    selected: List<SharedMediaTile>,
    current: List<SharedMediaTile>,
): List<SharedMediaTile> {
    val bySlot = current.associateBy { it.slot() }
    return selected.filter { photo ->
        val now = bySlot[photo.slot()]
        now == null || now.isVideo || now.reference != photo.reference
    }
}

/**
 * Some selected photos no longer resolve in the gallery, or one could not be read when [unreadable], so nothing was
 * shared. The gallery deselects [photos], so the next Share sends the rest.
 */
internal class SharedPhotosUnavailableException(
    val photos: List<SharedMediaTile>,
    val unreadable: Boolean = false,
) : IllegalStateException("${photos.size} selected photo(s) are no longer available")

/** Reading [photo]'s verified file failed with [cause], so the failure names the photo that stopped the share. */
private class SharedPhotoReadException(
    val photo: SharedMediaTile,
    cause: Throwable,
) : IOException("selected photo could not be read", cause)

/**
 * Shares the whole verified files of [photos] through one Android share sheet, with no caption and nothing else from
 * their messages. [currentPhotos] returns the gallery's current tiles, or null once the gallery no longer owns the
 * share; it is checked before anything is staged, again before the share sheet opens, and after a failed staging. A
 * selection that stopped resolving, or a photo whose file could not be read, fails with
 * [SharedPhotosUnavailableException] naming those photos, a set over the staging budget with
 * `OutboundShareTooLargeException`, and a lost owner cancels. Each interruption deletes every staged file and opens
 * no share sheet.
 */
@Suppress("LongParameterList", "TooGenericExceptionCaught")
internal suspend fun shareSelectedPhotos(
    context: Context,
    accountRef: String,
    photos: List<SharedMediaTile>,
    chooserTitle: String,
    currentPhotos: suspend () -> List<SharedMediaTile>?,
    acquireHandoff: (suspend (SharedMediaTile) -> OwnedAttachmentHandoff?)? = null,
    ownership: suspend (SharedMediaTile) -> SharedMediaOwnership? = { null },
    source: suspend (SharedMediaTile) -> AttachmentPlaintext,
) {
    require(photos.isNotEmpty()) { "No photos selected" }

    /** The selected photos that no longer resolve, or null once the gallery no longer owns the share. */
    suspend fun unavailable(): List<SharedMediaTile>? = currentPhotos()?.let { unavailableSelectedPhotos(photos, it) }

    requireSharedPhotosAvailable(unavailable())
    try {
        shareAttachmentsExternally(
            context = context,
            accountRef = accountRef,
            attachments =
                photos.map { photo ->
                    OutboundShareAttachment(
                        reference = photo.reference,
                        messageIdHex = photo.messageIdHex,
                        attachmentIndex = photo.attachmentIndex,
                        acquireHandoff = acquireHandoff?.let { acquire -> { readPhotoHandoff(photo, acquire) } },
                        ownership = ownership(photo),
                    ) { readPhoto(photo, source) }
                },
            chooserTitle = chooserTitle,
            beforeLaunch = { requireSharedPhotosAvailable(unavailable()) },
        )
    } catch (failure: Exception) {
        // A photo removed while it was read usually fails its read; report it as unavailable so it is deselected.
        val settled = failure is CancellationException || failure is SharedPhotosUnavailableException
        throw sharedPhotosFailure(failure, if (settled) null else unavailable(), photos)
    }
}

/**
 * [failure] of reading [photo], tagged with it, unless the disk is full: that is no fault of the photo, so it stays
 * selected and the share names the missing space.
 */
private fun photoReadFailure(
    photo: SharedMediaTile,
    failure: Exception,
): Exception = failure as? MarmotKitException.StorageFull ?: SharedPhotoReadException(photo, failure)

/** Acquires [photo]'s handoff lease, tagging read failures with the photo so it can be deselected. */
@Suppress("TooGenericExceptionCaught")
private suspend fun readPhotoHandoff(
    photo: SharedMediaTile,
    acquire: suspend (SharedMediaTile) -> OwnedAttachmentHandoff?,
): OwnedAttachmentHandoff? =
    try {
        acquire(photo)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        throw photoReadFailure(photo, failure)
    }

/** Cancels once the gallery lost the share, and fails while any selected photo is [unavailable]. */
private fun requireSharedPhotosAvailable(unavailable: List<SharedMediaTile>?) {
    if (unavailable == null) throw CancellationException("shared photo gallery owner changed")
    if (unavailable.isNotEmpty()) throw SharedPhotosUnavailableException(unavailable)
}

/** Reads [photo] through [source], tagging a failure with the photo so the share can name and deselect it. */
@Suppress("TooGenericExceptionCaught") // Any provider or download failure of this one photo is attributed to it.
private suspend fun readPhoto(
    photo: SharedMediaTile,
    source: suspend (SharedMediaTile) -> AttachmentPlaintext,
): AttachmentPlaintext =
    try {
        source(photo)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        throw photoReadFailure(photo, failure)
    }

/**
 * [failure], unless photos found [unavailable] after it explain it better, or it is one of [photos]' failed read or
 * copy, which becomes that photo's unavailability so the rest of the selection can still be shared. When both happen,
 * the photo that failed to read joins the [unavailable] ones, so the next Share does not stop on it again.
 */
private fun sharedPhotosFailure(
    failure: Exception,
    unavailable: List<SharedMediaTile>?,
    photos: List<SharedMediaTile>,
): Exception {
    val unreadable =
        when (failure) {
            is SharedPhotoReadException -> failure.photo
            is ShareSourceReadException -> photos.getOrNull(failure.source.attachmentIndex)
            else -> null
        }
    return when {
        !unavailable.isNullOrEmpty() ->
            SharedPhotosUnavailableException((unavailable + listOfNotNull(unreadable)).distinct()).apply {
                addSuppressed(failure.readCause())
            }
        unreadable != null ->
            SharedPhotosUnavailableException(listOf(unreadable), unreadable = true).apply {
                initCause(failure.readCause())
            }
        else -> failure
    }
}

/** The provider, download or copy failure behind a photo's failed read, or [this] for any other failure. */
private fun Exception.readCause(): Throwable {
    val tagged = this is SharedPhotoReadException || this is ShareSourceReadException
    return if (tagged) cause ?: this else this
}
