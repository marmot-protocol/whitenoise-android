package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.notifications.hasLegacyContactShortcuts
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** App-state inputs the private contact details owner reads at call time. */
internal interface AppContactDetailsHost {
    val activeAccountRef: String?
    val accounts: List<AccountSummaryFfi>
    val appLockCoversApp: Boolean
    val signOutInProgress: Boolean
    val wipeInProgress: Boolean
    val mutationsScope: CoroutineScope
    val profiles: AppProfilePresentations
    val chatsController: ChatsController?

    fun isContactRefBeingCleared(accountRef: String): Boolean

    fun refreshNotificationNickname(
        accountRef: String,
        accountIdHex: String,
    )

    suspend fun <T> marmotIo(block: suspend MarmotInterface.() -> T): T
}

/**
 * Account-scoped private contact naming and pictures: local nickname precedence in display names, the private
 * avatar override every write surface reads, and the save and refresh that keep them current.
 */
@Suppress("TooManyFunctions") // AppState delegates each contact detail entry point here so callers are unchanged.
internal class AppContactDetails(
    private val appContext: Context,
    private val contactPictureStore: ContactPictureStore,
    private val notificationContactRowPictures: NotificationContactRowPictures,
    private val host: AppContactDetailsHost,
) {
    // staleness-exempt: observable nickname versions invalidate narrowly keyed Compose projections.
    internal var contactNicknameRevision by mutableIntStateOf(0)
        private set

    /** Invalidates nickname-keyed projections after sign-out, or after a wipe removes an account's nicknames. */
    internal fun bumpContactNicknameRevision() {
        contactNicknameRevision += 1
    }

    /** Stores an account-scoped nickname and silently reconciles active notification sender lines. */
    fun setContactNickname(
        accountIdHex: String,
        nickname: String,
    ) {
        val account = contactNicknameAccountRefForAccess(host.activeAccountRef, host.accounts, accountIdHex) ?: return
        // Reject instead of racing an in-flight wipe clear: a write landing
        // after the clearing commit would resurrect the account's contact data.
        if (host.isContactRefBeingCleared(account)) return
        val updated =
            ContactNicknamePreferences.writeNickname(contactPictureStore.detailsStore, account, accountIdHex, nickname)
        if (updated) {
            publishContactDetails()
            contactNicknameRevision += 1
            host.profiles.revisions.bumpAccount(accountIdHex)
            host.refreshNotificationNickname(account, accountIdHex)
        }
    }

    /** The active account's committed notes for [accountIdHex], read during composition without the writers' lock. */
    fun contactNotes(accountIdHex: String): String? {
        val account =
            contactNicknameAccountRefForAccess(host.activeAccountRef, host.accounts, accountIdHex) ?: return null
        return contactPictureStore.records.notes(account, accountIdHex)
    }

    /** Stores the active account's private notes and publishes them to composition readers. */
    fun setContactNotes(
        accountIdHex: String,
        notes: String,
    ) {
        val account = contactNicknameAccountRefForAccess(host.activeAccountRef, host.accounts, accountIdHex) ?: return
        if (host.isContactRefBeingCleared(account)) return
        if (ContactNotesPreferences.writeNotes(contactPictureStore.detailsStore, account, accountIdHex, notes)) {
            publishContactDetails()
        }
    }

    /** Lets composition readers see a nickname or notes write that bypassed the picture store's own commit. */
    private fun publishContactDetails() {
        synchronized(ContactPictureStore.lock) { contactPictureStore.records.publishLocked() }
    }

    internal fun displayNameForAccount(
        accountRef: String?,
        accountIdHex: String,
    ): String {
        contactNicknameFor(accountRef, accountIdHex)?.let { return it }
        return host.profiles.networkDisplayName(accountIdHex)
    }

    /** Reads a private nickname for the explicitly captured account that owns an asynchronous UI result. */
    internal fun contactNicknameFor(
        accountRef: String?,
        accountIdHex: String,
    ): String? {
        // Intentional Compose snapshot read: cached title helpers are often
        // called from remember{} blocks that otherwise wouldn't observe local
        // nickname edits.
        contactNicknameRevision
        return contactNicknameWithoutRevision(accountRef, accountIdHex)
    }

    /** Reads a private nickname without observing global [contactNicknameRevision]; caller owns invalidation. */
    internal fun contactNicknameWithoutRevision(
        accountRef: String?,
        accountIdHex: String,
    ): String? {
        val account = contactNicknameAccountRefForAccess(accountRef, host.accounts, accountIdHex) ?: return null
        return contactPictureStore.records.nickname(account, accountIdHex)
    }

    internal fun contactDisplayNameCachedOrNull(accountIdHex: String): String? =
        contactDisplayNameCachedOrNull(
            accountRef = host.activeAccountRef,
            accountIdHex = accountIdHex,
        )

    internal fun contactDisplayNameCachedOrNull(
        accountRef: String?,
        accountIdHex: String,
    ): String? {
        contactNicknameFor(accountRef, accountIdHex)?.let { return it }
        return host.profiles.chatMemberNameCached(accountIdHex)
    }

    /**
     * Reads a contact's private nickname strictly from an already-warm in-memory snapshot without
     * acquiring the encrypted nickname store lock or reading disk (#5662).
     */
    internal fun contactNicknameIfWarmOrNull(
        accountRef: String?,
        accountIdHex: String,
    ): String? {
        contactNicknameRevision
        val account = contactNicknameAccountRefForAccess(accountRef, host.accounts, accountIdHex)
        return account?.let { contactPictureStore.records.nicknameIfWarm(it, accountIdHex) }
    }

    /**
     * Reads a contact's display name strictly from already-warm in-memory snapshots without acquiring
     * nickname, profile, or revision locks or mutating cache order (#5662).
     */
    internal fun contactDisplayNameIfWarmOrNull(
        accountRef: String?,
        accountIdHex: String,
        isValidCandidate: (String) -> Boolean = { true },
    ): String? {
        contactNicknameIfWarmOrNull(accountRef, accountIdHex)?.takeIf(isValidCandidate)?.let { return it }
        return host.profiles.peekChatMemberNameOrNull(accountIdHex)?.takeIf(isValidCandidate)
    }

    /**
     * Reads a contact's cached display name for [accountRef], validating the private nickname with
     * [isValidCandidate] before falling back to the hydrated public profile name (#5662).
     */
    internal fun contactDisplayNameCachedOrNull(
        accountRef: String?,
        accountIdHex: String,
        isValidCandidate: (String) -> Boolean,
    ): String? {
        contactNicknameFor(accountRef, accountIdHex)?.takeIf(isValidCandidate)?.let { return it }
        return host.profiles.chatMemberNameCached(accountIdHex)?.takeIf(isValidCandidate)
    }

    fun contactDisplayNameCached(accountIdHex: String): String {
        val cachedName = contactDisplayNameCachedOrNull(accountIdHex)
        return cachedName ?: host.profiles.cachedUnnamedTitle(accountIdHex)
    }

    @Suppress("MaxLineLength")
    internal fun contactDisplayNameCached(
        accountRef: String?,
        accountIdHex: String,
    ): String = contactDisplayNameCachedOrNull(accountRef, accountIdHex) ?: host.profiles.cachedUnnamedTitle(accountIdHex)

    /**
     * Pure cache snapshot used at the final Android write, including a cleared private choice. Without private pixels
     * in memory, as after a Clear, the choice shows what the chat row shows: the public picture, or the row's stored
     * copy (#3635), and only then the monogram. The app lock always shows the monogram.
     */
    @Suppress("ReturnCount") // Reject ineligible or revoked owners before accessing private pixels.
    internal fun contactAvatarOverride(
        account: String,
        contact: String,
    ): Pair<Boolean, android.graphics.Bitmap?> {
        if (host.isContactRefBeingCleared(account)) return true to null
        if (contactNicknameAccountRefForAccess(account, host.accounts, contact) == null ||
            !contactPictureStore.hasChoice(account, contact)
        ) {
            return false to null
        }
        if (host.appLockCoversApp) return true to null
        val private = contactPictureStore.reference(account, contact)?.cacheKey?.let(AvatarImageLoader::cachedImage)
        val published = host.profiles.cachedAvatarUrl(contact)
        return true to
            (
                private?.asAndroidBitmap()
                    ?: AvatarImageLoader.peekBitmap(published)
                    ?: contactRowPicture(account, contact)
            )
    }

    /**
     * #3635: the stored picture [account]'s chat rows show for [contact], archived ones included, when the chat list
     * already decoded it, else the one a notification's late refresh last decoded for their row, such as for a push
     * into a dead process or an account whose chat list is not open.
     */
    private fun contactRowPicture(
        account: String,
        contact: String,
    ): android.graphics.Bitmap? =
        host.chatsController
            ?.takeIf { it.boundAccountRef == account }
            ?.let { it.items + it.archivedItems }
            ?.readyContactRowPicture(account, contact)
            ?: notificationContactRowPictures.ready(account, contact)

    /** Bounded local file decode shares the first-post deadline; it can never acquire a public URL. */
    internal suspend fun warmPrivateContactAvatar(
        account: String,
        contact: String,
    ) {
        val eligible = contactNicknameAccountRefForAccess(account, host.accounts, contact) != null
        if (!eligible || host.isContactRefBeingCleared(account)) return
        val ref = contactPictureStore.reference(account, contact) ?: return
        val lifetime = AvatarImageLoader.currentCacheLifetime()
        runCatchingCancellable {
            val domain =
                dev.ipf.whitenoise.android.media.MediaTrustDomain
                    .local(account)
            AvatarImageLoader.loadStored(ref.cacheKey, lifetime, domain) {
                withContext(Dispatchers.IO) { contactPictureStore.read(ref) }
            }
        }
    }

    /** Display-only private avatar handle; public profile and export callers keep using [avatarUrl]. */
    fun contactAvatarSource(
        accountIdHex: String,
        accountRef: String?,
        refreshOnMiss: Boolean = true,
    ): String? {
        val publicUrl = host.profiles.avatarUrl(accountIdHex, refreshOnMiss)
        val picture = privatePicture(accountIdHex, accountRef) ?: return publicUrl
        return dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
            .source(picture, publicUrl)
    }

    /**
     * The photo that [accountRef] keeps of [accountIdHex], or null while that account is signed out or being cleared.
     * It only reads this device, while [contactAvatarSource] also has the person's published profile looked up.
     */
    fun privatePicture(
        accountIdHex: String,
        accountRef: String?,
    ): ContactPictureReference? {
        contactNicknameRevision
        val account = contactNicknameAccountRefForAccess(accountRef, host.accounts, accountIdHex) ?: return null
        val signedIn = host.accounts.any { it.label == account && !it.signedOut }
        val readable = signedIn && !host.isContactRefBeingCleared(account)
        return if (readable) contactPictureStore.reference(account, accountIdHex) else null
    }

    /** Resolves platform-owned opaque metadata only against currently signed-in local identities. */
    internal fun contactAvatarOverrideForScope(
        scope: String,
        contact: String,
    ): Pair<Boolean, android.graphics.Bitmap?> {
        val owner =
            host.accounts.firstOrNull {
                !it.signedOut &&
                    dev.ipf.whitenoise.android.notifications
                        .conversationShortcutAccountScope(it.label) == scope
            } ?: return false to null
        return contactAvatarOverride(owner.label, contact)
    }

    /** Commits one captured editor atomically and invalidates every account-owned identity presentation. */
    internal suspend fun saveContactPrivateDetails(
        account: String,
        contact: String,
        nickname: String,
        notes: String,
        picture: ContactPictureChange,
        ownerIsCurrent: () -> Boolean,
    ): Boolean {
        val saved =
            withContext(Dispatchers.IO) {
                contactPictureStore.save(account, contact, nickname, notes, picture) {
                    ownerIsCurrent() &&
                        host.activeAccountRef == account &&
                        !host.signOutInProgress &&
                        !host.wipeInProgress &&
                        !host.isContactRefBeingCleared(account) &&
                        contactNicknameAccountRefForAccess(account, host.accounts, contact) != null
                }
            }
        if (saved) {
            // The editor's scope may already be cancelled by a configuration change while the record has landed.
            withContext(NonCancellable) {
                // A nickname-only Save changes no pixels, so every cached avatar stays decoded. A picture change
                // retires only this contact's private pixels, so the stored chat row picture a Clear falls back to
                // stays decoded (#3635).
                val retired = ContactPictureStore.cacheKeyPrefix(account, contact)
                if (picture !is ContactPictureChange.Keep && retired != null) {
                    AvatarImageLoader.clearStoredAvatarsWithPrefix(retired)
                }
                warmPrivateContactAvatar(account, contact)
                contactNicknameRevision += 1
                host.profiles.revisions.bumpAccount(contact)
                host.mutationsScope.launch { refreshPrivateContactPresentation(account, contact, adoptLegacy = true) }
            }
        }
        return saved
    }

    /** Reconciles existing platform pixels from the current cache without starting a public image fetch. */
    internal suspend fun refreshPrivateContactPresentation(
        account: String,
        contact: String,
        adoptLegacy: Boolean = false,
    ) {
        host.refreshNotificationNickname(account, contact)
        // An evicted private bitmap must not downgrade a current platform icon to its monogram.
        warmPrivateContactAvatar(account, contact)
        withContext(Dispatchers.IO) {
            runCatchingCancellable {
                val platform =
                    dev.ipf.whitenoise.android.notifications
                        .ContactPictureShortcutPlatform(appContext)
                val legacy =
                    if (adoptLegacy && platform.hasLegacyContactShortcuts(account)) {
                        withTimeoutOrNull(1_500L) { legacyPrivatePictureConversation(account, contact) }
                    } else {
                        null
                    }
                dev.ipf.whitenoise.android.notifications.refreshContactPictureShortcuts(
                    appContext,
                    account,
                    contact,
                    currentAvatar = { contactAvatarOverride(account, contact).second },
                    isCurrent = {
                        val signedIn = host.accounts.any { it.label == account && !it.signedOut }
                        signedIn && !host.isContactRefBeingCleared(account)
                    },
                    platform = platform,
                    legacyConversationId = legacy?.first,
                    legacyConversationIcon = legacy?.second ?: false,
                )
            }
        }
    }

    /** At most two local native reads adopt the canonical DM without scanning or caching the account's chats. */
    @Suppress("ReturnCount") // Fail closed at each unavailable or mismatched native ownership boundary.
    private suspend fun legacyPrivatePictureConversation(
        account: String,
        contact: String,
    ): Pair<String, Boolean>? {
        val existing =
            host.marmotIo { existingDirectConversation(account, contact) }?.takeIf { it.reusable } ?: return null
        val row = host.marmotIo { presentedChatListRow(account, existing.groupIdHex) } ?: return null
        val owner = host.accounts.firstOrNull { it.label == account }?.accountIdHex
        val item = chatListItemFromProjection(row.row, row.presentation, row.avatarAsset, activeAccountIdHex = owner)
        val peer =
            item.avatarAccount
        if (peer != contact || row.row.groupIdHex != existing.groupIdHex) return null
        val contactIcon =
            !GroupProjector.ownsGroupPicture(item.group, row.avatarAsset, row.presentation.avatarSource.isPeerSourced())
        return existing.groupIdHex to contactIcon
    }
}
