package dev.ipf.whitenoise.android.state

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupProjector
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.notifications.ConversationShortcutWrites
import dev.ipf.whitenoise.android.notifications.NoPinnedConversations
import dev.ipf.whitenoise.android.notifications.PinRefreshFingerprint
import dev.ipf.whitenoise.android.notifications.PinnedConversationCapability
import dev.ipf.whitenoise.android.notifications.PinnedConversationPicture
import dev.ipf.whitenoise.android.notifications.PinnedConversationPresentation
import dev.ipf.whitenoise.android.notifications.PinnedConversationShortcuts
import dev.ipf.whitenoise.android.notifications.PinnedConversationTokens
import dev.ipf.whitenoise.android.notifications.ShortcutPublicationReceipt
import dev.ipf.whitenoise.android.notifications.UserEventNotificationGroup
import dev.ipf.whitenoise.android.notifications.prepareEmojiLabels
import dev.ipf.whitenoise.android.notifications.resolvePinnedConversationPicture
import dev.ipf.whitenoise.android.share.MAX_SHARE_SHORTCUTS
import dev.ipf.whitenoise.android.share.ShareShortcutPublisher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/** App-state inputs the launcher shortcut publisher reads at call time. */
internal interface AppLauncherShortcutHost {
    val activeAccountRef: String?
    val runtimeGeneration: Int
    val mutationsScope: CoroutineScope
    val accounts: List<AccountSummaryFfi>
    val appLockScreenVisible: Boolean
    val appLockEvaluationPending: Boolean

    fun isContactRefBeingCleared(accountRef: String): Boolean

    /** The cached public avatar URL for [accountIdHex], if its profile presentation is resolved. */
    fun profileAvatarUrl(accountIdHex: String): String?

    fun contactPictureOverride(
        account: String,
        item: ChatListItem,
    ): Pair<Boolean, Bitmap?>

    fun displayTitle(
        item: ChatListItem,
        copy: GroupTitleCopy,
    ): String

    suspend fun preloadChatListItem(
        account: String,
        groupIdHex: String,
    ): ChatListItem
}

/**
 * Direct Share and pinned-conversation launcher shortcuts. Publications are replaced by newer ones and
 * bound to the captured account, runtime generation, publication token and presentation revision.
 */
internal class AppLauncherShortcuts(
    private val appContext: Context,
    private val contactPictureStore: ContactPictureStore,
    private val host: AppLauncherShortcutHost,
) {
    private val shareShortcutPublisher =
        ShareShortcutPublisher(
            appContext,
            avatarOverride = { account, item -> host.contactPictureOverride(account, item) },
        )
    internal var shareShortcutPublishJob: Job? = null
    internal var pinnedShortcutRefreshJob: Job? = null
    internal var previousShortcutsHideJob: Job? = null
    internal var hideShortcutsActionForTest: (() -> Unit)? = null
    private val shortcutHideGeneration = AtomicLong()
    private val shortcutHideMutex = Mutex()
    internal val pinnedShortcutPresentationRevision = AtomicLong()

    /**
     * Cancels any in-flight share-shortcut publish for the departing account and hides prior Direct Share targets
     * on a generation-fenced background IO coroutine so account publication never blocks on ShortcutManager IPC.
     * Newer hide requests supersede older ones, while runtime replacement never suppresses hiding departing targets.
     */
    fun scheduleHidePreviousAccountShortcuts(hide: () -> Unit) {
        val generation = shortcutHideGeneration.incrementAndGet()
        val priorPublish = shareShortcutPublishJob?.also { it.cancel() }
        shareShortcutPublishJob = null
        previousShortcutsHideJob =
            host.mutationsScope.launch(Dispatchers.IO) {
                shortcutHideMutex.withLock {
                    priorPublish?.join()
                    if (shortcutHideGeneration.get() != generation) {
                        return@withLock
                    }
                    runCatchingCancellable {
                        // Publications write under this lock, so any write already admitted for a departed
                        // account lands before this hide and none can follow it.
                        synchronized(UserEventNotificationGroup.mutationLock) {
                            (hideShortcutsActionForTest ?: hide).invoke()
                        }
                    }.onFailure { failure ->
                        appStateDebug(failure) { "background direct-share shortcut hide failed" }
                    }
                }
            }
    }

    /** What the broad pin refresh last wrote, apart from Direct Share, since pins can sit outside its top eight. */
    private val pinnedShortcutReceipt =
        ShortcutPublicationReceipt<PinRefreshFingerprint>(ConversationShortcutWrites::pins)

    /** The account the launcher last reported no pins for, so avatar ticks with none pinned skip its query. */
    private val noPinsReceipt = NoPinnedConversations()

    /** Publishes Direct Share, then refreshes pinned labels, replacing any earlier publication still in flight. */
    fun publishShareShortcuts(chats: List<ChatListItem>) {
        val accountRef = host.activeAccountRef ?: return
        val runtime = host.runtimeGeneration
        val publicationGeneration = PinnedConversationTokens.captureRequest()
        val presentationRevision = pinnedShortcutPresentationRevision.incrementAndGet()
        val titleCopy = notificationGroupTitleCopy(appContext)
        val shareTitles =
            chats
                .filterNot { it.group.pendingConfirmation }
                .take(MAX_SHARE_SHORTCUTS)
                .associate { item -> item.group.groupIdHex to host.displayTitle(item, titleCopy) }
        shareShortcutPublishJob?.cancel()
        val pendingHide = previousShortcutsHideJob
        shareShortcutPublishJob =
            host.mutationsScope.launch {
                runCatchingCancellable {
                    pendingHide?.join()
                    withContext(Dispatchers.IO) {
                        shareShortcutPublisher.publishWithEmojiLabels(
                            accountRef,
                            chats,
                            {
                                val ownsRuntime =
                                    isActive && host.activeAccountRef == accountRef && host.runtimeGeneration == runtime
                                val ownsPublication =
                                    PinnedConversationTokens.isPublicationCurrent(publicationGeneration)
                                ownsRuntime && ownsPublication
                            },
                        ) { item -> shareTitles[item.group.groupIdHex].orEmpty() }
                    }
                    refreshPinnedConversationPresentation(
                        accountRef,
                        runtime,
                        publicationGeneration,
                        presentationRevision,
                        chats,
                        titleCopy,
                    )
                }.onFailure { failure -> appStateDebug(failure) { "share shortcut publication failed" } }
            }
    }

    /**
     * Decoded avatar pixels change only pin presentation, so they never re-issue the Direct Share inventory;
     * a newer refresh replaces an older one still waiting for the launcher.
     */
    fun refreshPinnedShortcuts(chats: List<ChatListItem>) {
        val accountRef = host.activeAccountRef ?: return
        val runtime = host.runtimeGeneration
        val publicationGeneration = PinnedConversationTokens.captureRequest()
        val presentationRevision = pinnedShortcutPresentationRevision.incrementAndGet()
        val titleCopy = notificationGroupTitleCopy(appContext)
        pinnedShortcutRefreshJob?.cancel()
        pinnedShortcutRefreshJob =
            host.mutationsScope.launch {
                runCatchingCancellable {
                    refreshPinnedConversationPresentation(
                        accountRef,
                        runtime,
                        publicationGeneration,
                        presentationRevision,
                        chats,
                        titleCopy,
                    )
                }.onFailure { failure -> appStateDebug(failure) { "pinned shortcut presentation refresh failed" } }
            }
    }

    /** Resolves private contact pixels at the final launcher write; group-owned pictures retain precedence. */
    internal fun pinnedConversationPresentation(
        account: String,
        item: ChatListItem,
        title: String,
    ): PinnedConversationPresentation {
        val peer =
            item.avatarAccount
                ?.takeUnless { GroupProjector.ownsGroupPicture(item) }
        return PinnedConversationPresentation(
            title = title,
            contact = peer,
            currentPicture = { pinnedConversationPicture(account, item, peer) },
        )
    }

    /** Resolve pixels and their opaque selection together; cache eviction cannot impersonate a picture removal. */
    private fun pinnedConversationPicture(
        account: String,
        item: ChatListItem,
        peer: String?,
    ): PinnedConversationPicture {
        val available = host.accounts.any { it.label == account && !it.signedOut }
        if (!available || host.appLockScreenVisible || host.isContactRefBeingCleared(account)) {
            return PinnedConversationPicture(null)
        }
        val privatePeer = peer?.takeIf { contactNicknameAccountRefForAccess(account, host.accounts, it) != null }
        val privateRef = privatePeer?.let { contactPictureStore.reference(account, it) }
        val publicFallback =
            privatePeer?.takeIf { contactPictureStore.hasChoice(account, it) }?.let { host.profileAvatarUrl(it) }
        val sources =
            sequence {
                privateRef?.let { ref ->
                    val read = { AvatarImageLoader.cachedImage(ref.cacheKey)?.asAndroidBitmap() }
                    yield("private:${ref.cacheKey}" to read)
                }
                publicFallback?.let { url -> yield("public:$url" to { AvatarImageLoader.peekBitmap(url) }) }
                val nativeSources =
                    firstFrameGroupAvatarSources(item, account) { contact -> host.profileAvatarUrl(contact) }
                for ((kind, key) in nativeSources) {
                    val read = { firstFrameGroupAvatarSeed(sequenceOf(kind to key), account)?.image?.asAndroidBitmap() }
                    yield("$kind:$key" to read)
                }
            }
        return resolvePinnedConversationPicture(
            account,
            AvatarImageLoader.currentCacheLifetime(),
            sources,
        )
    }

    /**
     * Approval may outlive a private-picture edit and the bounded chat projection. Re-read its exact native row;
     * failed lookup, account changes and cold approval leave the scrubbed pin generic until a later refresh.
     * Existing broad jobs finish first; this narrow update never invalidates another pin's queued presentation.
     */
    internal suspend fun refreshApprovedPinnedShortcut(capability: PinnedConversationCapability) {
        val account = capability.accountRef
        val runtime = host.runtimeGeneration
        if (!canRefreshApprovedPin(account, runtime)) return
        val revision = pinnedShortcutPresentationRevision.get()
        shareShortcutPublishJob?.join()
        pinnedShortcutRefreshJob?.join()
        if (pinnedShortcutPresentationRevision.get() != revision) return
        val item = host.preloadChatListItem(account, capability.groupIdHex)
        val available = item.group.selfMembership == SelfMembershipFfi.MEMBER && !item.group.pendingConfirmation
        if (available && canRefreshApprovedPin(account, runtime)) {
            val title = host.displayTitle(item, notificationGroupTitleCopy(appContext))
            appContext.prepareEmojiLabels(listOf(title))
            val presentation = pinnedConversationPresentation(account, item, title)
            withContext(Dispatchers.IO) {
                val tokens = PinnedConversationTokens.create(appContext)
                PinnedConversationShortcuts(appContext).refresh(account, mapOf(capability.groupIdHex to presentation)) {
                    isActive &&
                        canRefreshApprovedPin(account, runtime) &&
                        pinnedShortcutPresentationRevision.get() == revision &&
                        tokens.isValid(capability)
                }
            }
        }
    }

    /** A background callback never switches accounts or publishes through an undecided or showing App Lock. */
    private fun canRefreshApprovedPin(
        account: String,
        runtime: Int,
    ): Boolean =
        host.activeAccountRef == account &&
            host.runtimeGeneration == runtime &&
            !host.appLockScreenVisible &&
            !host.appLockEvaluationPending &&
            host.accounts.any { it.label == account && it.isSignedInSigningAccount() }

    /**
     * Rebuilds approved pins' labels and cached pixels for one captured account/runtime; no pins means no work, and
     * pins unchanged since this refresher last wrote them are left alone.
     */
    private suspend fun refreshPinnedConversationPresentation(
        accountRef: String,
        runtime: Int,
        publicationGeneration: Long,
        presentationRevision: Long,
        chats: List<ChatListItem>,
        titleCopy: GroupTitleCopy,
    ) {
        val shortcuts = withContext(Dispatchers.IO) { PinnedConversationShortcuts(appContext) }
        val hasPins = withContext(Dispatchers.IO) { shortcuts.hasPinnedConversations(accountRef, noPinsReceipt) }
        val ownsRuntime =
            currentCoroutineContext().isActive &&
                host.activeAccountRef == accountRef &&
                host.runtimeGeneration == runtime
        val ownsPublication =
            withContext(Dispatchers.IO) { PinnedConversationTokens.isPublicationCurrent(publicationGeneration) }
        if (!hasPins || !ownsRuntime || !ownsPublication) return
        if (pinnedShortcutPresentationRevision.get() != presentationRevision) return
        val presentations =
            chats.associate { item ->
                item.group.groupIdHex.lowercase(Locale.ROOT) to
                    pinnedConversationPresentation(accountRef, item, host.displayTitle(item, titleCopy))
            }
        appContext.prepareEmojiLabels(presentations.values.map { it.title })
        withContext(Dispatchers.IO) {
            shortcuts.refresh(accountRef, presentations, pinnedShortcutReceipt) {
                isActive &&
                    host.activeAccountRef == accountRef &&
                    host.runtimeGeneration == runtime &&
                    pinnedShortcutPresentationRevision.get() == presentationRevision
            }
        }
    }
}
