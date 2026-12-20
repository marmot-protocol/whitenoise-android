package dev.ipf.whitenoise.android.ui.common

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.marmotkit.AvatarAssetFfi
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.core.encryptedGroupAvatarCacheKey
import dev.ipf.whitenoise.android.state.ChatListAvatarSource
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.firstFrameGroupAvatarSources
import dev.ipf.whitenoise.android.state.isRenderable
import java.lang.ref.WeakReference

/** Short-lived decoded-pixel pins for at most one bounded visible working set, not a protocol cache. */
internal data class PreparedGroupAvatarPixels(
    val accountRef: String?,
    val runtimeGeneration: Int,
    val lifetime: Long,
    val images: Map<String, ImageBitmap>,
    val retained: List<PreparedAvatarImage> = emptyList(),
    val recordLoaded: ((AvatarAssetFfi, ImageBitmap) -> Unit)? = null,
    val compatibility: RetainedGroupCompatibilityPixels? = null,
    val lookup: ((AvatarAssetFfi) -> PreparedAvatarImage?)? = null,
) {
    fun matchesOwner(
        accountRef: String?,
        runtimeGeneration: Int,
        lifetime: Long,
    ): Boolean =
        this.accountRef == accountRef &&
            this.runtimeGeneration == runtimeGeneration &&
            this.lifetime == lifetime

    /** Records an exact completed load; absent loads and previous-revision fallback never enter the window. */
    fun recordCompleted(
        asset: AvatarAssetFfi?,
        image: ImageBitmap?,
    ) {
        if (asset != null && image != null) recordLoaded?.invoke(asset, image)
    }

    fun imageFor(
        asset: AvatarAssetFfi?,
        key: String?,
    ): ImageBitmap? = key?.let { images[it] ?: exactFrame(asset)?.image }

    /** Classification is reusable only for the exact selected revision, never fallback pixels. */
    fun animationClassificationFor(asset: AvatarAssetFfi?): Boolean? = exactFrame(asset)?.animationClassification

    /** A revision refresh may reuse known pixels, but a removed or different selection never can. */
    fun retainedFor(asset: AvatarAssetFfi?): ImageBitmap? = retainedFrame(asset)?.image

    private fun exactFrame(asset: AvatarAssetFfi?): PreparedAvatarImage? {
        val frame = retainedFrame(asset)
        return frame?.takeIf { it.asset.contentRevision == asset?.contentRevision }
    }

    private fun retainedFrame(asset: AvatarAssetFfi?): PreparedAvatarImage? =
        asset?.takeIf { it.isRenderable() }?.let { current ->
            lookup?.invoke(current)
                ?: retained.firstOrNull { it.asset.target == current.target && it.asset.reference == current.reference }
        }
}

internal data class CompatibilityAvatarSelection(
    val row: String,
    val sources: Map<ChatListAvatarSource, String>,
)

/** The encrypted fallback remains drawable while a legacy URL is unavailable. */
internal fun chatRowCompatibilityAvatarSelection(
    item: ChatListItem,
    accountRef: String?,
    avatarUrl: (String) -> String?,
): CompatibilityAvatarSelection {
    val sources = firstFrameGroupAvatarSources(item, accountRef) { item.selectedAvatarUrl ?: avatarUrl(it) }.toMap()
    val encryptedFallback =
        encryptedGroupAvatarCacheKey(accountRef, item.group)?.let { ChatListAvatarSource.ENCRYPTED_GROUP to it }
    return CompatibilityAvatarSelection(
        item.group.groupIdHex,
        if (encryptedFallback == null) sources else sources + encryptedFallback,
    )
}

/** A compatibility image belongs to a selected row and the exact URL or encrypted image key. */
internal class RetainedGroupCompatibilityPixels {
    private data class Picture(
        val source: ChatListAvatarSource,
        val key: String,
        val image: ImageBitmap,
    )

    private var rows: Map<String, Map<ChatListAvatarSource, String>> = emptyMap()
    private val rowIncluded = HashMap<String, MutableState<Boolean>>()
    private val evictedRowIncluded = HashMap<String, WeakReference<MutableState<Boolean>>>()
    private val pictures = mutableMapOf<String, Picture>()

    /** Retire pictures when their row leaves the working set or the projection changes its source. */
    fun select(selected: List<CompatibilityAvatarSelection>) {
        val available = selected.associate { it.row to it.sources }
        val previous = rows
        pictures.entries.removeAll { (row, picture) -> available[row]?.get(picture.source) != picture.key }
        rows = available
        for (row in previous.keys) {
            if (row !in available) {
                (rowIncluded[row] ?: evictedRowIncluded[row]?.get())?.let { state ->
                    if (state.value) state.value = false
                }
            }
        }
        for (row in available.keys) {
            if (row !in previous) {
                val state = rowIncluded[row] ?: evictedRowIncluded.remove(row)?.get()?.also { rowIncluded[row] = it }
                if (state != null && !state.value) state.value = true
            }
        }
        trimRowIncluded(available.keys)
    }

    /** Moves excess excluded inclusion slots to weak references so still-composed observers stay live. */
    private fun trimRowIncluded(availableKeys: Set<String>) {
        if (rowIncluded.size <= MAX_COMPATIBILITY_ROW_STATES) return
        val iter = rowIncluded.entries.iterator()
        while (iter.hasNext() && rowIncluded.size > MAX_COMPATIBILITY_ROW_STATES) {
            val entry = iter.next()
            if (entry.key !in availableKeys) {
                evictedRowIncluded[entry.key] = WeakReference(entry.value)
                iter.remove()
            }
        }
        evictedRowIncluded.values.removeAll { it.get() == null }
    }

    /** A row that drew before its first measurement can record on the next composition. */
    fun includes(row: String): Boolean {
        val slot =
            rowIncluded.getOrPut(row) {
                evictedRowIncluded.remove(row)?.get()?.also { it.value = row in rows } ?: mutableStateOf(row in rows)
            }
        return slot.value
    }

    /** A changed URL or image hash can never reuse the former picture. */
    fun imageFor(
        row: String,
        source: ChatListAvatarSource,
        key: String,
    ): ImageBitmap? = pictures[row]?.takeIf { it.source == source && it.key == key }?.image

    /** Records displayed compatibility pixels after layout selection. Private pictures retain their own owner. */
    fun record(
        row: String,
        source: ChatListAvatarSource,
        key: String?,
        image: ImageBitmap?,
    ) {
        if (rows[row]?.get(source) != key || PrivateContactAvatarLoader.isPrivate(key)) return
        if (key != null && image != null) pictures[row] = Picture(source, key, image)
    }
}

private const val MAX_COMPATIBILITY_ROW_STATES = 128

/** The exact validated revision these pixels depict; never label fallback pixels as a newer revision. */
internal data class PreparedAvatarImage(
    val asset: AvatarAssetFfi,
    val image: ImageBitmap,
    val animationClassification: Boolean? = null,
)
