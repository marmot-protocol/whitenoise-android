package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NotificationUpdateFfi
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.NotificationChannelWriteGuard
import dev.ipf.whitenoise.android.notifications.NotificationProfilesState
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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
        readNotificationUpgradeTarget(account, previous)
    },
): List<NotificationUpgradePostGate> {
    val identity = chatUpgradeOwner(owner) ?: return emptyList()
    val selectionEpoch = chatMuteOwner.upgradeSelectionLifetime.capture().takeIf { activeAccountRef == owner }
    return withContext(Dispatchers.IO) {
        chatMuteOwner.upgrades.prepare(this@prepareChatPreferences, identity, incomingId, selectionEpoch, resolve)
    }
}

/** An existing child bypasses speculative discovery, but journaled moves can still veto delivery. */
internal suspend fun WhiteNoiseAppState.upgradePostGates(update: NotificationUpdateFfi) =
    prepareChatPreferences(update.accountRef, update.groupIdHex).let { gates ->
        val shortcut = conversationShortcutId(update.accountRef, update.groupIdHex)
        if (shortcut == null || gates.none(::isUnrecordedUpgrade)) return@let gates
        val existing =
            withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    conversationNotificationRouting.existingChild(
                        NotificationChannelSpec.forUpdate(update),
                        shortcut,
                        conversationVibrationPreferences.pattern(update.accountRef, update.groupIdHex),
                    )
                }.getOrNull()
            }
        if (existing == null) gates else gates.filterNot(::isUnrecordedUpgrade)
    }

/** An unrecorded relationship does not determine delivery for an existing conversation channel. */
private fun isUnrecordedUpgrade(gate: NotificationUpgradePostGate): Boolean =
    when (gate) {
        is NotificationUpgradePostGate.Delivery -> false
        is NotificationUpgradePostGate.Verification -> !gate.knownPredecessor && gate.recordedDestination == null
    }

/** Use a fresh native read when a first post waits on an unverified predecessor. */
internal suspend fun WhiteNoiseAppState.readNotificationUpgradeTarget(
    account: String,
    previous: String,
): String? = marmotIo { presentedChatListRow(account, previous)?.row?.groupIdHex }

/** A foreground move belongs to a selection. A background move belongs to its signed-in account. */
internal data class ChatUpgradeMove(
    val owner: ChatUpgradeOwner,
    val previous: String,
    val target: String,
    val selectionEpoch: Long?,
    val cleanupEpoch: Long,
) {
    private class NotificationChoices {
        @Volatile var readyTarget: String? = null
    }

    private var notificationChoices = NotificationChoices()

    /** Null until the channel and all delivery choices are ready to use. */
    val notificationTarget: String? get() = notificationChoices.readyTarget

    /** First posts already waiting on this predecessor must see the latest verified attempt finish. */
    fun continueNotificationMove(previous: ChatUpgradeMove) {
        notificationChoices = previous.notificationChoices
        if (!target.equals(previous.target, ignoreCase = true)) notificationChoices.readyTarget = null
    }

    /** Each retry needs fresh native confirmation before it can copy choices to a replacement. */
    suspend fun refreshRetryTarget(readReplacement: suspend (String, String) -> String?): ChatUpgradeMove? {
        val refreshed =
            runCatchingCancellable { readReplacement(owner.label, previous) }
                .getOrNull()
                ?.takeUnless { it.isBlank() || previous.equals(it, ignoreCase = true) } ?: return null
        if (target.equals(refreshed, ignoreCase = true)) return this
        return copy(target = refreshed).also { it.continueNotificationMove(this) }
    }

    /** Account and platform cleanup both bound a delayed attempt. */
    suspend fun current(app: WhiteNoiseAppState): Boolean = owns(app) && receiptCurrent(app) && owns(app)

    /** The receipt can still use a redacted alert after a selection change, but never after cleanup. */
    suspend fun receiptCurrent(app: WhiteNoiseAppState): Boolean =
        ownsAccount(app) &&
            withContext(Dispatchers.IO) {
                upgradeStillAllowed(cleanupEpoch, owner.label, previous, target)
            } &&
            ownsAccount(app)

    /** Recheck this fence in the serialized stores without acquiring the Android channel lock. */
    fun owns(app: WhiteNoiseAppState): Boolean =
        ownsAccount(app) &&
            app.ownsUpgradeSelection(
                owner.label,
                selectionEpoch,
            )

    /** An account removal, sign-out or replacement invalidates the previously captured identity. */
    fun ownsAccount(app: WhiteNoiseAppState): Boolean = app.chatUpgradeOwner(owner.label) == owner

    /** Recheck account ownership inside the migration's serialized writes. */
    suspend fun apply(
        app: WhiteNoiseAppState,
        readReplacement: suspend (String, String) -> String?,
    ): Boolean =
        app.moveChatPreferences(
            owner,
            previous,
            target,
            cleanupEpoch,
            notificationChoicesReady = { notificationChoices.readyTarget = it },
            readReplacement = readReplacement,
        ) { owns(app) }

    /** Verify and move the intermediate chat first so its newer saved choices keep precedence. */
    suspend fun recoverRecorded(app: WhiteNoiseAppState): Boolean {
        val resolve = app::readNotificationUpgradeTarget
        val result = reconcileNotification(app, resolve, recordedDestination = target)
        val latest = result.verifiedReplacement ?: return result.postGate !is NotificationUpgradePostGate.Verification
        val retargeted = copy(target = latest)
        if (!retargeted.current(app)) return true

        val updated = retargeted.reconcileNotification(app, resolve, recordedDestination = latest)
        return updated.postGate !is NotificationUpgradePostGate.Verification && updated.verifiedReplacement == null
    }

    /** A native read verifies the relationship. Only the original selection can move local choices. */
    suspend fun reconcileNotification(
        app: WhiteNoiseAppState,
        resolve: suspend (String, String) -> String?,
        recordedDestination: String? = null,
        verifyWithoutMoving: Boolean = false,
    ): ChatUpgradeCheck =
        app.chatMuteOwner.upgrades.withLookup(owner, previous) {
            val canRead = if (verifyWithoutMoving) receiptCurrent(app) else owns(app)
            if (!canRead) return@withLookup ChatUpgradeCheck(complete = false)
            val result = runCatchingCancellable { resolve(owner.label, previous) }
            val resolved = result.getOrNull()
            when {
                result.isFailure -> checkRecordedDestination(app, resolve, recordedDestination)
                !target.equals(resolved, ignoreCase = true) ->
                    ChatUpgradeCheck(
                        complete = true,
                        verifiedReplacement = resolved?.takeUnless { it.equals(previous, ignoreCase = true) },
                    )
                verifyWithoutMoving ->
                    ChatUpgradeCheck(
                        complete = false,
                        postGate =
                            NotificationUpgradePostGate.Verification(
                                this,
                                recordedDestination,
                                knownPredecessor = true,
                            ),
                    )
                else -> app.chatMuteOwner.upgrades.movePreferences(app, this, recordedDestination, resolve)
            }
        }

    /** A fresh read of the recorded destination can rule a different chat in or out without moving settings. */
    private suspend fun checkRecordedDestination(
        app: WhiteNoiseAppState,
        resolve: suspend (String, String) -> String?,
        recordedDestination: String?,
    ): ChatUpgradeCheck {
        if (!ownsAccount(app)) return ChatUpgradeCheck(complete = false)
        val resolvedDestination =
            recordedDestination
                ?.takeUnless { target.equals(it, ignoreCase = true) }
                ?.let { runCatchingCancellable { resolve(owner.label, it) }.getOrNull() }
                ?.takeUnless { it.isBlank() || previous.equals(it, ignoreCase = true) }
        val knownPredecessor = target.equals(resolvedDestination ?: recordedDestination, ignoreCase = true)
        // A recorded move still governs redacted delivery for its signed-in account after a selection change.
        val canVerify = if (recordedDestination == null) owns(app) else receiptCurrent(app)
        // Leave this check uncached until a fresh predecessor lookup succeeds.
        val ruledOut = resolvedDestination != null && !knownPredecessor
        val gate =
            if (!canVerify || ruledOut) {
                null
            } else {
                NotificationUpgradePostGate.Verification(this, recordedDestination, knownPredecessor)
            }
        return ChatUpgradeCheck(complete = false, postGate = gate, ruledOut = ruledOut)
    }
}

/** Discovery output plus the exact immutable store snapshots inspected, so Session stays current after reloads. */
internal data class NotificationPreferenceDiscovery(
    val preferenceIds: Set<String>,
    val pendingMoves: Map<String, String>,
    val inventory: Long,
    val members: Set<String>,
    val unmutedMembers: Set<String>,
    val modes: ChatNotificationState,
    val alerts: Map<String, Boolean>,
    val vibration: Long,
    val profiles: NotificationProfilesState,
)

/** A first post waits for either a keyed verification or a verified move's delivery choices. */
internal sealed interface NotificationUpgradePostGate {
    val move: ChatUpgradeMove
    val recordedDestination: String?

    data class Verification(
        override val move: ChatUpgradeMove,
        override val recordedDestination: String?,
        val knownPredecessor: Boolean,
    ) : NotificationUpgradePostGate

    data class Delivery(
        override val move: ChatUpgradeMove,
        override val recordedDestination: String? = null,
    ) : NotificationUpgradePostGate
}

/** Whether the lookup can be cached and any unfinished work that gates posting to its target. */
internal data class ChatUpgradeCheck(
    val complete: Boolean,
    val postGate: NotificationUpgradePostGate? = null,
    val verifiedReplacement: String? = null,
    /** This destination is unrelated to the receipt, even though the predecessor read cannot be cached. */
    val ruledOut: Boolean = false,
)

/** Foreground captures are retired by a selection change, even after returning to the same account. */
private fun WhiteNoiseAppState.ownsUpgradeSelection(
    owner: String,
    selectionEpoch: Long?,
): Boolean =
    selectionEpoch == null ||
        (activeAccountRef == owner && chatMuteOwner.upgradeSelectionLifetime.isCurrent(selectionEpoch))

/**
 * A single notification receiver owns this cache. A new account, runtime or immutable settings
 * snapshot invalidates it. Concurrent posts share one lookup, and subsequent messages in the
 * same chat need no native calls. Bound the cache independently of account size.
 */
internal class NotificationChatUpgrades {
    private data class ScheduledMove(
        var move: ChatUpgradeMove,
        val readReplacement: suspend (String, String) -> String?,
        val job: Job,
    )

    private val mutex = Mutex()
    private val lookups = Array(LOOKUP_STRIPES) { Mutex() }
    private val moveRetries = mutableMapOf<Pair<ChatUpgradeOwner, String>, ScheduledMove>()

    /** Order foreground and background reads through publication, without retaining a lock per chat. */
    suspend fun <T> withLookup(
        owner: ChatUpgradeOwner,
        previous: String,
        lookup: suspend () -> T,
    ): T {
        val key = owner to previous.lowercase()
        return lookups[Math.floorMod(key.hashCode(), lookups.size)].withLock { lookup() }
    }

    /** Called under [withLookup]. Newer verified work supersedes an earlier retry for the same predecessor. */
    suspend fun movePreferences(
        app: WhiteNoiseAppState,
        move: ChatUpgradeMove,
        recordedDestination: String? = null,
        readReplacement: suspend (String, String) -> String?,
    ): ChatUpgradeCheck {
        val gate = NotificationUpgradePostGate.Delivery(move, recordedDestination)
        if (!move.current(app)) return ChatUpgradeCheck(complete = false, postGate = gate)
        val key = move.owner to move.previous.lowercase()
        val previous = synchronized(moveRetries) { moveRetries[key] }
        previous?.let { move.continueNotificationMove(it.move) }
        // A foreground probe of the same replacement must not retire an account-owned retry on the next switch.
        val continued = previous?.takeIf { it.move.shouldContinueFor(app, move) }
        val attempt = continued?.move ?: move
        val read = continued?.readReplacement ?: readReplacement
        val moved = attempt.apply(app, read)
        val retryNeeded = !moved && attempt.current(app)
        val scheduled =
            synchronized(moveRetries) {
                val pending = moveRetries[key]
                if (retryNeeded && pending?.move == attempt) return@synchronized pending
                moveRetries.remove(key)
                pending?.job?.cancel()
                if (!retryNeeded) return@synchronized null
                val job = app.mutationsScope.launch(start = CoroutineStart.LAZY) { retryMove(app, attempt, read) }
                ScheduledMove(attempt, read, job).also {
                    moveRetries[key] = it
                    job.invokeOnCompletion {
                        synchronized(moveRetries) {
                            if (moveRetries[key]?.job === job) moveRetries.remove(key)
                        }
                    }
                }
            }
        scheduled?.job?.start()
        val canPost = move.owns(app) && move.target.equals(move.notificationTarget, ignoreCase = true)
        return ChatUpgradeCheck(moved, if (canPost) null else gate)
    }

    /** A foreground read of the same target must keep an existing account-owned background retry. */
    private suspend fun ChatUpgradeMove.shouldContinueFor(
        app: WhiteNoiseAppState,
        newer: ChatUpgradeMove,
    ): Boolean =
        newer.selectionEpoch != null &&
            selectionEpoch == null &&
            target.equals(newer.target, ignoreCase = true) &&
            current(app)

    /** Retry only the failed predecessor under the same lock as its foreground and push reads. */
    private suspend fun retryMove(
        app: WhiteNoiseAppState,
        move: ChatUpgradeMove,
        readReplacement: suspend (String, String) -> String?,
    ) {
        val key = move.owner to move.previous.lowercase()
        val retryJob = currentCoroutineContext()[Job]
        var active = move
        var attempt = 0
        while (active.current(app)) {
            delay(chatUpgradeRetryDelayMillis(attempt++))
            val finished =
                withLookup(move.owner, move.previous) {
                    if (!active.current(app)) return@withLookup true
                    val refreshed = active.refreshRetryTarget(readReplacement) ?: return@withLookup false
                    if (refreshed !== active) {
                        active = refreshed
                        synchronized(moveRetries) {
                            moveRetries[key]?.takeIf { it.job === retryJob }?.move = refreshed
                        }
                    }
                    !active.current(app) || active.apply(app, readReplacement)
                }
            if (finished) return
        }
    }

    private val sessions = mutableMapOf<String, Session>()
    private val pendingDiscoveryRetries = mutableMapOf<String, ChatUpgradeOwner>()

    @Volatile private var starting: Map<String, ChatUpgradeOwner> = emptyMap()

    /** Records that cold-start preference discovery hit an unavailable store for [owner] and must retry. */
    fun noteDiscoveryUnavailable(owner: ChatUpgradeOwner) {
        synchronized(pendingDiscoveryRetries) { pendingDiscoveryRetries[owner.label] = owner }
    }

    /** Clears any pending cold-start discovery retry for [owner] once inventory reads succeed cleanly. */
    fun clearDiscoveryRetry(owner: ChatUpgradeOwner) {
        synchronized(pendingDiscoveryRetries) {
            if (pendingDiscoveryRetries[owner.label] == owner) pendingDiscoveryRetries.remove(owner.label)
        }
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
        private val pendingMoves = discovery.pendingMoves
        private val inventory = discovery.inventory
        private val members = discovery.members
        private val unmutedMembers = discovery.unmutedMembers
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
                unmutedMembers === app.memberMutePreferences.explicitUnmutes() &&
                modes === app.chatMutePreferences.state.value &&
                alerts === app.conversationAlertPreferences.state.value &&
                vibration == app.conversationVibrationPreferences.revision() &&
                profiles === app.notificationProfiles.state.value

        /** Cache a completed lookup only while every result still belongs to this signed-in account. */
        suspend fun reconcile(
            app: WhiteNoiseAppState,
            incomingId: String,
            selectionEpoch: Long?,
            resolve: suspend (String, String) -> String?,
        ): List<NotificationUpgradePostGate> {
            if (incomingId in checked || preferenceIds.isEmpty() || !current(app)) return emptyList()
            val postGates = mutableListOf<NotificationUpgradePostGate>()
            var complete = true
            for (id in preferenceIds) {
                if (id.equals(incomingId, ignoreCase = true)) continue
                val epoch = NotificationChannelWriteGuard.captureEpoch()
                val move = ChatUpgradeMove(identity, id, incomingId, selectionEpoch, epoch)
                val result = reconcileReceiptPredecessor(app, move, pendingMoves[id], resolve)
                result.postGate?.let(postGates::add)
                if (!move.ownsAccount(app)) return postGates
                if (!result.complete || !move.owns(app)) complete = false
            }
            if (complete) {
                checked += incomingId
                if (checked.size > MAX_CHECKED_CHATS) checked.remove(checked.first())
            }
            return postGates
        }

        /** Retain unchecked journal entries after a switch. Only a direct match can authorize delivery. */
        private suspend fun reconcileReceiptPredecessor(
            app: WhiteNoiseAppState,
            move: ChatUpgradeMove,
            recordedDestination: String?,
            resolve: suspend (String, String) -> String?,
        ): ChatUpgradeCheck {
            val result =
                if (move.owns(app)) {
                    move.reconcileNotification(app, resolve, recordedDestination)
                } else {
                    ChatUpgradeCheck(complete = false)
                }
            val checked = result.postGate != null || result.complete || result.ruledOut
            if (checked || move.owns(app)) return result
            return if (recordedDestination != null && move.receiptCurrent(app)) {
                result.copy(
                    postGate =
                        NotificationUpgradePostGate.Verification(
                            move,
                            recordedDestination,
                            knownPredecessor = move.target.equals(recordedDestination, ignoreCase = true),
                        ),
                )
            } else {
                result
            }
        }
    }

    /** Never let an old runtime or a removed account migrate preferences from a suspended lookup. */
    suspend fun prepare(
        app: WhiteNoiseAppState,
        identity: ChatUpgradeOwner,
        incomingId: String,
        selectionEpoch: Long?,
        resolve: suspend (String, String) -> String?,
    ): List<NotificationUpgradePostGate> =
        mutex.withLock {
            val signedIn = app.accounts.filterNot { it.signedOut }.mapTo(hashSetOf()) { it.label }
            sessions.keys.retainAll(signedIn)
            val owner = identity.label
            if (!app.ownsUpgradeSelection(owner, selectionEpoch) || app.chatUpgradeOwner(owner) != identity) {
                return@withLock emptyList()
            }
            val session =
                sessions[owner]?.takeIf { it.current(app) }
                    ?: run {
                        var ready = true
                        val discovery =
                            app.discoverNotificationPreferences(owner, listOf(incomingId)) { ready = false }
                        if (app.chatUpgradeOwner(owner) != identity) return@withLock emptyList()
                        Session(identity, discovery).also {
                            if (ready) sessions[owner] = it else sessions.remove(owner)
                        }
                    }
            session.reconcile(app, incomingId, selectionEpoch, resolve)
        }

    private companion object {
        const val MAX_CHECKED_CHATS = 256
        const val LOOKUP_STRIPES = 32
    }
}
