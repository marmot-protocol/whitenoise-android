package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.notifications.NotificationChannelWriteGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Include archived conversations, which can also have an alert override from the previous release. */
internal suspend fun WhiteNoiseAppState.indexLegacyAlertGroups(
    localAccounts: List<AccountSummaryFfi>,
    marmot: MarmotInterface,
) {
    indexLegacyAlertGroups(localAccounts) { account ->
        marmot.chatList(account, includeArchived = true).map { it.groupIdHex }
    }
}

/**
 * Before network catch-up can hide a retired row, recover the ids behind pre-index alert hashes.
 * Include signed-in background accounts. A match only authorizes a later lookup by the old id.
 * A notification still needs MDK to resolve that id to the incoming group before moving anything.
 */
internal suspend fun WhiteNoiseAppState.indexLegacyAlertGroups(
    localAccounts: List<AccountSummaryFfi>,
    readIds: suspend (String) -> List<String>,
) {
    chatMuteOwner.upgrades.beginBootstrap(localAccounts, runtimeGeneration)
    val alerts = conversationAlertPreferences
    val resources = alerts.resources
    val inventory = runCatching { ChatUpgradeInventory(appContext, voiceDraftEvictions.draftStore) }.getOrNull()
    val signedInAccounts = localAccounts.filterNot { it.signedOut }
    val globallyMatched = hashSetOf<String>()
    var storeReadable = true
    if (inventory != null) {
        for (account in signedInAccounts) {
            val owner = account.label
            val identity = ChatUpgradeOwner(owner, account.accountIdHex, runtimeGeneration)
            runCatchingCancellable {
                inventory.rememberPins(owner, resources) { chatUpgradeOwner(owner) == identity }
                globallyMatched += inventory.matchedHashes(owner, resources.entries(owner).keys)
            }.onFailure {
                storeReadable = false
                appStateDebug(it) { "chat upgrade inventory read unavailable" }
            }
        }
    }
    for (account in signedInAccounts) {
        val owner = account.label
        val generation = runtimeGeneration
        val legacy = alerts.needsLegacyIndex(owner)
        val needsInventoryIds =
            inventory != null && (!storeReadable || inventory.needsIds(owner, globallyMatched, resources))
        if (!legacy && !needsInventoryIds) continue
        runCatchingCancellable {
            val ids = readIds(owner)
            if (legacy) alerts.groupIdsForAccount(owner, ids)
            val identity = ChatUpgradeOwner(owner, account.accountIdHex, generation)
            if (inventory != null) {
                val matchedIds =
                    inventory.rememberMatched(owner, ids, resources) { chatUpgradeOwner(owner) == identity }
                globallyMatched += inventory.matchedHashes(owner, matchedIds)
                if (storeReadable) {
                    inventory.settleUnmatched(owner, globallyMatched, resources) {
                        chatUpgradeOwner(owner) == identity
                    }
                }
            }
        }.onFailure { appStateDebug(it) { "chat upgrade inventory unavailable" } }
    }
}

/**
 * A push can start a headless process or belong to a signed-in account with no chat list.
 * Read only keyed rows for chats with device-specific choices before checking notification eligibility.
 * Never derive a redirect from sender identity, matching names or hints.
 */
internal suspend fun WhiteNoiseAppState.prepareChatPreferences(
    owner: String,
    incomingId: String,
    resolve: suspend (String, String) -> String? = { account, previous ->
        marmotIo { presentedChatListRow(account, previous)?.row?.groupIdHex }
    },
) {
    val identity = chatUpgradeOwner(owner) ?: return
    withContext(Dispatchers.IO) {
        chatMuteOwner.upgrades.prepare(this@prepareChatPreferences, identity, incomingId, resolve)
    }
}

/**
 * A single notification receiver owns this cache. A new account, runtime or immutable settings
 * snapshot invalidates it. Concurrent posts share one lookup, and subsequent messages in the
 * same chat need no native calls. Bound the cache independently of account size.
 */
internal class NotificationChatUpgrades {
    private val mutex = Mutex()
    private val lookups = Array(LOOKUP_STRIPES) { Mutex() }

    /** Order foreground and background reads through publication, without retaining a lock per chat. */
    suspend fun <T> withLookup(
        owner: ChatUpgradeOwner,
        previous: String,
        lookup: suspend () -> T,
    ): T {
        val key = owner to previous.lowercase()
        return lookups[Math.floorMod(key.hashCode(), lookups.size)].withLock { lookup() }
    }

    private val sessions = mutableMapOf<String, Session>()
    private val pendingDiscoveryRetries = mutableMapOf<String, ChatUpgradeOwner>()

    @Volatile private var starting: Map<String, ChatUpgradeOwner> = emptyMap()

    /** Counts recorded failures, so that a pass can tell whether one was recorded while it ran. */
    var discoveryFailures = 0
        get() = synchronized(pendingDiscoveryRetries) { field }
        private set

    /** Records that cold-start preference discovery hit an unavailable store for [owner] and must retry. */
    fun noteDiscoveryUnavailable(owner: ChatUpgradeOwner) {
        synchronized(pendingDiscoveryRetries) {
            pendingDiscoveryRetries[owner.label] = owner
            discoveryFailures++
        }
    }

    /**
     * Ends the pending discovery retry for [owner] after a pass that read and saved everything. Returns false and
     * keeps the retry when a failure was recorded after [failuresBefore], the count from when that pass began.
     */
    fun clearDiscoveryRetry(
        owner: ChatUpgradeOwner,
        failuresBefore: Int,
    ): Boolean =
        synchronized(pendingDiscoveryRetries) {
            if (discoveryFailures != failuresBefore) return@synchronized false
            if (pendingDiscoveryRetries[owner.label] == owner) pendingDiscoveryRetries.remove(owner.label)
            true
        }

    /** Whether [currentOwner] still needs a cold-start preference discovery retry after an earlier store failure. */
    fun needsDiscoveryRetry(
        label: String?,
        currentOwner: ChatUpgradeOwner?,
    ): Boolean =
        synchronized(pendingDiscoveryRetries) {
            val pending = pendingDiscoveryRetries[label]
            pending != null && pending == currentOwner
        }

    /** The receiver can start before the account inventory is published in a headless process. */
    fun beginBootstrap(
        accounts: List<AccountSummaryFfi>,
        generation: Int,
    ) {
        starting =
            accounts.filterNot { it.signedOut }.associate {
                it.label to ChatUpgradeOwner(it.label, it.accountIdHex, generation)
            }
    }

    /** Never fall back to a stale inventory after activation, a failed start, or runtime disposal. */
    fun endBootstrap() {
        starting = emptyMap()
    }

    /** Only the cold-start notification listener may use the local inventory before its first refresh. */
    fun startingOwner(
        label: String?,
        generation: Int,
    ): ChatUpgradeOwner? = starting[label]?.takeIf { it.generation == generation }

    private class Session(
        val identity: ChatUpgradeOwner,
        discovery: NotificationPreferenceDiscovery,
    ) {
        val preferenceIds: Set<String> = discovery.preferenceIds
        private val inventory = discovery.inventory
        private val members = discovery.members
        private val modes = discovery.modes
        private val alerts = discovery.alerts
        private val vibration = discovery.vibration
        private val profiles = discovery.profiles
        private val checked = linkedSetOf<String>()

        /** Store snapshots are immutable and replaced on edits, so the common check is constant time. */
        fun current(app: WhiteNoiseAppState): Boolean =
            identity == app.chatUpgradeOwner(identity.label) &&
                inventory == ChatUpgradeResources.revision &&
                members === app.memberMutePreferences.state.value &&
                modes === app.chatMutePreferences.state.value &&
                alerts === app.conversationAlertPreferences.state.value &&
                vibration === app.conversationVibrationPreferences.state.value &&
                profiles === app.notificationProfiles.state.value

        /** Cache a completed lookup only while every result still belongs to this signed-in account. */
        suspend fun reconcile(
            app: WhiteNoiseAppState,
            incomingId: String,
            resolve: suspend (String, String) -> String?,
        ) {
            if (incomingId in checked || preferenceIds.isEmpty() || !current(app)) return
            var complete = true
            for (id in preferenceIds) {
                if (id.equals(incomingId, ignoreCase = true)) continue
                val epoch = NotificationChannelWriteGuard.captureEpoch()
                val success =
                    app.chatMuteOwner.upgrades.withLookup(identity, id) {
                        if (app.chatUpgradeOwner(identity.label) != identity) return@withLookup false
                        val result = runCatchingCancellable { resolve(identity.label, id) }
                        val matches = incomingId.equals(result.getOrNull(), ignoreCase = true)
                        result.isSuccess && (!matches || app.moveChatPreferences(identity, id, incomingId, epoch))
                    }
                if (app.chatUpgradeOwner(identity.label) != identity) return
                if (!success) complete = false
            }
            if (complete) {
                checked += incomingId
                if (checked.size > MAX_CHECKED_CHATS) checked.remove(checked.first())
            }
        }
    }

    /** Never let an old runtime or a removed account migrate preferences from a suspended lookup. */
    suspend fun prepare(
        app: WhiteNoiseAppState,
        identity: ChatUpgradeOwner,
        incomingId: String,
        resolve: suspend (String, String) -> String?,
    ) {
        mutex.withLock {
            val signedIn = app.accounts.filterNot { it.signedOut }.mapTo(hashSetOf()) { it.label }
            sessions.keys.retainAll(signedIn)
            val owner = identity.label
            if (app.chatUpgradeOwner(owner) != identity) return@withLock
            val session =
                sessions[owner]?.takeIf { it.current(app) }
                    ?: run {
                        var ready = true
                        val discovery =
                            app.discoverNotificationPreferences(owner, listOf(incomingId)) { ready = false }
                        if (app.chatUpgradeOwner(owner) != identity) return@withLock
                        Session(identity, discovery).also {
                            if (ready) sessions[owner] = it else sessions.remove(owner)
                        }
                    }
            session.reconcile(app, incomingId, resolve)
        }
    }

    private companion object {
        const val MAX_CHECKED_CHATS = 256
        const val LOOKUP_STRIPES = 32
    }
}
