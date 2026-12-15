package dev.ipf.whitenoise.android.core

import android.util.Base64
import androidx.compose.ui.graphics.ImageBitmap
import dev.ipf.whitenoise.android.state.ContactPictureReference
import dev.ipf.whitenoise.android.state.ContactPictureStore
import dev.ipf.whitenoise.android.state.StalenessGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Display-only image handles. They contain opaque record identifiers, never private filesystem paths.
 * They are intercepted before the public profile fetch boundary and share its bounded bitmap cache.
 */
@Suppress("ReturnCount", "TooManyFunctions") // Cohesive private contact handle loader; untrusted handles fail closed.
internal object PrivateContactAvatarLoader {
    private const val PREFIX = "private-contact-avatar:"
    private val HASH = Regex("[a-f0-9]{64}")
    private val FILE = Regex("[a-f0-9-]{36}\\.(?:enc|png)")

    @Volatile private var store: ContactPictureStore? = null

    @Volatile private var activeAccount: (() -> String?)? = null

    /** Installs only the process application's private store, never a screen or activity reference. */
    fun attach(
        value: ContactPictureStore,
        account: (() -> String?)? = null,
    ) {
        store = value
        activeAccount = account
    }

    /** A protocol sanitizer deliberately rejects this non-network display handle. */
    fun isPrivate(source: String?): Boolean = source?.startsWith(PREFIX) == true

    /** The original published fallback stays separate and is fetched under MDK policy. */
    fun source(
        reference: ContactPictureReference,
        publishedUrl: String?,
    ): String {
        val fallback = ProfileSanitizer.protocolImageUrl(publishedUrl).orEmpty()
        val encoded = Base64.encodeToString(fallback.toByteArray(Charsets.UTF_8), Base64.NO_WRAP or Base64.URL_SAFE)
        return "$PREFIX${reference.owner}:${reference.contact}:${reference.fileName}:$encoded"
    }

    /**
     * Returns [source] with any embedded published HTTP(S) fallback URL stripped, preserving only the local private
     * override reference so a missing or corrupt file renders the monogram instead of fetching remote media.
     */
    fun withoutPublishedFallback(source: String): String? {
        val reference = parse(source)?.first ?: return null
        return source(reference, publishedUrl = null)
    }

    /** A viewer must immediately drop a handle when its originating account is no longer displayed. */
    fun belongsToActiveAccount(source: String): Boolean {
        val reference = parse(source)?.first ?: return false
        val account = activeAccount ?: return true
        return store?.belongsToAccount(reference, account()) == true
    }

    /** An explicitly displayed local account cannot borrow a private handle from another owner. */
    fun belongsToAccount(
        source: String,
        accountRef: String?,
    ): Boolean {
        val reference = parse(source)?.first ?: return false
        return store?.belongsToAccount(reference, accountRef) == true
    }

    /**
     * Reads cached pixels for an explicit displayed owner, or the live active owner when none is supplied. A handle
     * whose stored picture exists answers only with that picture, never its public fallback: a caller keeps what it
     * reads first, so the picture the override replaces must not appear while the stored one is read.
     */
    fun peek(
        source: String,
        accountRef: String? = null,
    ): ImageBitmap? {
        val selection = parse(source) ?: return null
        val current = currentReference(selection.first, accountRef)
        if (current != null) return AvatarImageLoader.cachedImage(current.cacheKey)
        return selection.second?.let(AvatarImageLoader::peek)
    }

    /**
     * Decodes under the displayed account; a missing/corrupt file uses only its public fallback, and a read a network
     * recovery retired gives null so the recovery retry reads it again. [onStoredMissing] runs
     * once the stored file is known not to give pixels, before that fallback is fetched.
     */
    suspend fun load(
        source: String,
        accountRef: String? = null,
        profileOwner: String? = null,
        onStoredMissing: () -> Unit = {},
    ): ImageBitmap? {
        val selection =
            parse(source) ?: run {
                onStoredMissing()
                return null
            }
        val lifetime = AvatarImageLoader.currentCacheLifetime()
        val recovery = AvatarLoadRecovery.currentRevision()
        val current = currentReference(selection.first, accountRef)
        val owner = accountRef ?: activeAccount?.invoke()
        val image = current?.let { decodeStoredContactPicture(store, it, owner, lifetime) }
        val expired = AvatarImageLoader.currentCacheLifetime() != lifetime
        if (expired || current != currentReference(selection.first, accountRef)) return null
        if (image != null) return image
        // A network recovery retired the read, not a missing file: stay empty so its retry reads the file again.
        if (current != null && AvatarLoadRecovery.currentRevision() != recovery) return null
        onStoredMissing()
        // The fallback is the contact's published picture.
        val published =
            dev.ipf.whitenoise.android.media.MediaTrustDomain
                .publicProfiles(accountRef ?: activeAccount?.invoke())
        return selection.second?.let { AvatarImageLoader.load(it, published, profileOwner) }
    }

    /**
     * Decodes only [reference]'s stored file for [accountRef] into the shared cache, for a screen about to show it.
     * There is no public fallback, so nothing is fetched; a missing file gives null and a replaced handle reads its
     * newer selection.
     */
    suspend fun loadStored(
        reference: ContactPictureReference,
        accountRef: String,
    ): ImageBitmap? {
        val lifetime = AvatarImageLoader.currentCacheLifetime()
        val current = currentReference(reference, accountRef) ?: return null
        return decodeStoredContactPicture(store, current, accountRef, lifetime, abandonable = true)
    }

    /**
     * Adopts pixels another consumer publishes for this handle's stored picture, or for its public fallback once no
     * stored picture is selected, without reading the private file itself (#3557). Every wake goes back through
     * [peek], so ownership is revalidated and another account's handle never adopts anything.
     */
    suspend fun awaitCached(
        source: String,
        accountRef: String? = null,
        lifetime: Long,
    ): ImageBitmap? {
        val selection = parse(source) ?: return null
        val stored = currentReference(selection.first, accountRef)?.cacheKey
        val keys = stored?.let(::setOf) ?: setOfNotNull(selection.second)
        if (keys.isEmpty()) return null
        return AvatarImageLoader.awaitPublication(keys, lifetime) { peek(source, accountRef) }
    }

    /** Revalidates display ownership before resolving a newer immutable selection for a captured handle. */
    private fun currentReference(
        reference: ContactPictureReference,
        accountRef: String?,
    ): ContactPictureReference? {
        val selectedStore = store ?: return null
        val account = activeAccount
        val owner = accountRef ?: account?.invoke()
        if ((accountRef != null || account != null) && !selectedStore.belongsToAccount(reference, owner)) return null
        return selectedStore.current(reference)
    }

    /** Accepts only the private-handle namespace and separates its opaque record from a public fallback. */
    private fun parse(source: String): Pair<ContactPictureReference, String?>? {
        if (!isPrivate(source) || source.length > MAX_SOURCE_LENGTH) return null
        val parts = source.removePrefix(PREFIX).split(':', limit = HANDLE_PARTS)
        if (parts.size != HANDLE_PARTS) return null
        if (!HASH.matches(parts[0]) || !HASH.matches(parts[1]) || !FILE.matches(parts[2])) return null
        val fallback =
            runCatching { String(Base64.decode(parts[3], Base64.NO_WRAP or Base64.URL_SAFE), Charsets.UTF_8) }
                .getOrNull()
                ?.let(ProfileSanitizer::protocolImageUrl)
        return ContactPictureReference(parts[0], parts[1], parts[2]) to fallback
    }

    private const val HANDLE_PARTS = 4
    private const val MAX_SOURCE_LENGTH = 16_384
}

// A stored private contact picture is only drawn on this device, so it decodes in the local domain.
private suspend fun decodeStoredContactPicture(
    store: ContactPictureStore?,
    reference: ContactPictureReference,
    owner: String?,
    lifetime: Long,
    abandonable: Boolean = false,
): ImageBitmap? {
    val domain =
        dev.ipf.whitenoise.android.media.MediaTrustDomain
            .local(owner)
    return AvatarImageLoader.loadStored(reference.cacheKey, lifetime, domain, abandonable) {
        withContext(Dispatchers.IO) { store?.read(reference) }
    }
}

/** Wakes visible missing-avatar requests after validated internet becomes usable again. */
internal object AvatarLoadRecovery {
    private val lock = Any()
    private val lifetime = StalenessGuard()
    private val changes = MutableStateFlow(lifetime.capture())
    val revision = changes.asStateFlow()

    /** The app calls this only on its validated false-to-true internet transition. */
    fun onNetworkRestored() = retireAndNotify()

    /** A request made before native initialization must not wait for a later network transition. */
    fun onFetcherAvailable() = retireAndNotify()

    /**
     * The recovery revision a read captures before it starts. Retirement and the advance share [lock], so a read that
     * a recovery retired sees a later revision once its retired result returns.
     */
    fun currentRevision(): Long = synchronized(lock) { changes.value }

    /** Retire both loaders before publishing the event so resumed rows cannot join old work. */
    private fun retireAndNotify() {
        synchronized(lock) {
            AvatarImageLoader.prepareForRecovery()
            GroupAvatarImageLoader.prepareForRecovery()
            changes.value = lifetime.advance()
        }
    }
}
