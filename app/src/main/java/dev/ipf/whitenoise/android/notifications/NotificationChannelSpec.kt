package dev.ipf.whitenoise.android.notifications

import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Recognizes channels from older installs for ownership and privacy cleanup.
 * Existing parent channels stay dormant on upgrade so Android does not count them as deleted categories.
 */
internal const val LEGACY_AGENT_ACTIVITY_CHANNEL_ID = "agent_activity_v1"

/**
 * Stable Android notification channel identities and the routing that maps a
 * [NotificationUpdateFfi] to the channel it belongs on.
 *
 * Channel IDs are a permanent contract with the OS: once created, Android won't
 * let an app rename or re-key a channel (only delete + recreate, which discards
 * the user's per-channel sound / vibration / importance overrides). So these IDs
 * are frozen — never change the string literals.
 *
 * Routing is kept as pure functions (no Android types) so the kind/payload ->
 * channel mapping is unit-testable without an instrumented device.
 *
 * The persistent foreground-service notification keeps its own long-lived
 * channel defined in [NotificationStreamForegroundService]; it is intentionally
 * NOT redefined here.
 */
enum class NotificationChannelSpec(
    val id: String,
    val importance: ChannelImportance,
    internal val conversationPolicy: ConversationChannelPolicy,
    val launcherBadgeByDefault: Boolean,
) {
    /** 1:1 conversation messages. */
    DIRECT_MESSAGES(
        "messages_dm",
        ChannelImportance.HIGH,
        ConversationChannelPolicy.REQUIRED_CHILD,
        launcherBadgeByDefault = true,
    ),

    /** Group conversation messages. */
    GROUP_MESSAGES(
        "messages_group",
        ChannelImportance.HIGH,
        ConversationChannelPolicy.REQUIRED_CHILD,
        launcherBadgeByDefault = true,
    ),

    /**
     * Messages that mention the local user. High importance and routed ahead of
     * the DM/group split so the highest-signal unread can be muted and surfaced
     * independently of ordinary conversation traffic.
     */
    MENTIONS(
        "mentions",
        ChannelImportance.HIGH,
        ConversationChannelPolicy.GLOBAL_UNTIL_OVERRIDE,
        launcherBadgeByDefault = true,
    ),

    /**
     * Reactions to the local user's messages, on their own channel so they can
     * be muted independently. High importance so a reaction heads-up like a
     * message.
     */
    REACTIONS(
        "reactions_v2",
        ChannelImportance.HIGH,
        ConversationChannelPolicy.GLOBAL_UNTIL_OVERRIDE,
        launcherBadgeByDefault = false,
    ),

    /**
     * Replies from an AI agent: quiet by default so routine results do not sound like a person's message. One global
     * channel, so the OS settings page is the single place to make agent answers louder or silent.
     */
    AGENT_REPLIES(
        "agent_replies_v1",
        ChannelImportance.LOW,
        ConversationChannelPolicy.GLOBAL_ONLY,
        launcherBadgeByDefault = false,
    ),

    /** Welcomes and group-join events. High importance so an invite heads-up. */
    INVITES(
        "invites_v2",
        ChannelImportance.HIGH,
        ConversationChannelPolicy.GLOBAL_UNTIL_OVERRIDE,
        launcherBadgeByDefault = false,
    ),

    /** Removal and role changes that affect the local user's group membership. */
    GROUP_MEMBERSHIP(
        "group_membership_v1",
        ChannelImportance.HIGH,
        ConversationChannelPolicy.GLOBAL_ONLY,
        launcherBadgeByDefault = false,
    ),

    /** Zapstore app-update availability notices. Low importance: visible, no buzz. */
    APP_UPDATES(
        "app_updates_v1",
        ChannelImportance.LOW,
        ConversationChannelPolicy.GLOBAL_ONLY,
        launcherBadgeByDefault = false,
    ),

    /** Unknown sign-ins deserve a quiet review, even if nothing indicates key misuse. */
    SIGN_IN_REVIEW(
        "sign_in_review_v1",
        ChannelImportance.DEFAULT,
        ConversationChannelPolicy.GLOBAL_ONLY,
        launcherBadgeByDefault = false,
    ),

    /** High importance only when MDK reports evidence of key misuse. */
    ACCOUNT_SECURITY(
        "account_security_v1",
        ChannelImportance.HIGH,
        ConversationChannelPolicy.GLOBAL_ONLY,
        launcherBadgeByDefault = false,
    ),

    /** Presentation-only summary. Child channels and their existing settings own every alert. */
    USER_EVENT_SUMMARY(
        "user_event_summary_v1",
        // LOW can hide the group's only icon when Android hides silent status-bar icons.
        // Explicit null sound/vibration, setSilent and GROUP_ALERT_CHILDREN suppress summary alerts.
        ChannelImportance.DEFAULT,
        ConversationChannelPolicy.GLOBAL_ONLY,
        launcherBadgeByDefault = false,
    ),
    ;

    companion object {
        /**
         * Map a notification to its channel using only the signals the FFI
         * payload actually carries:
         *  - GROUP_INVITE                       -> invites
         *  - membership/admin state change      -> group membership
         *  - NEW_MESSAGE with a reaction emoji  -> reactions
         *  - NEW_MESSAGE from an agent          -> agent replies, unless it mentions the local user
         *  - NEW_MESSAGE, DM                    -> direct messages
         *  - NEW_MESSAGE, group                 -> group messages
         */
        fun forUpdate(update: NotificationUpdateFfi): NotificationChannelSpec = forUpdate(update, agentAware = true)

        /**
         * The channel a chat's own per-chat switches govern. An agent's message counts as the chat's Direct or Group
         * message here, so turning those off in a chat also silences its agent.
         */
        fun chatSettingFor(update: NotificationUpdateFfi) = forUpdate(update, agentAware = false)

        private fun forUpdate(
            update: NotificationUpdateFfi,
            agentAware: Boolean,
        ): NotificationChannelSpec =
            when (update.trigger) {
                NotificationTriggerFfi.GROUP_INVITE -> INVITES
                NotificationTriggerFfi.REMOVED_FROM_GROUP,
                NotificationTriggerFfi.MADE_ADMIN,
                NotificationTriggerFfi.REMOVED_AS_ADMIN,
                -> GROUP_MEMBERSHIP
                NotificationTriggerFfi.NEW_MESSAGE ->
                    when {
                        // Route off the same sanitized-emoji predicate the
                        // formatter uses for tag/id/body, so the two sites can't
                        // disagree and post a reaction on the REACTIONS channel
                        // while it reuses the message card's identity.
                        LocalNotificationFormatter.isReaction(update) -> REACTIONS
                        // Mentions take precedence over the DM/group split: a
                        // mention is the highest-signal message, on its own channel.
                        update.isMention -> MENTIONS
                        // The host remembers agent senders on intake; a mention still alerts as a mention.
                        agentAware && AgentSenderRegistry.isAgent(update) -> AGENT_REPLIES
                        update.isDm -> DIRECT_MESSAGES
                        else -> GROUP_MESSAGES
                    }
            }
    }
}

/**
 * Whether an event category participates in Android's per-conversation channel
 * hierarchy. Keeping this sealed to three supported policies prevents a new
 * category from accidentally inheriting eager child creation.
 */
internal enum class ConversationChannelPolicy {
    REQUIRED_CHILD,
    GLOBAL_UNTIL_OVERRIDE,
    GLOBAL_ONLY,
}

/**
 * Android importance levels, mirrored as a framework-free enum so routing stays
 * unit-testable. Mapped to `NotificationManager.IMPORTANCE_*` at channel
 * creation time.
 */
enum class ChannelImportance {
    HIGH,
    DEFAULT,
    LOW,
}

/**
 * Chat members the app has seen send an agent item. Notification routing reads it so a message from one of them is
 * posted on the quiet Agent replies channel. The core library marks only its legacy agent events, so the host keeps
 * this list itself; it is in memory and refilled as messages arrive.
 */
internal object AgentSenderRegistry {
    private const val MAX_ENTRIES = 256
    private val agents = LinkedHashSet<String>()

    /** Optional hook invoked when an agent sender is remembered so durable stores can mirror it. */
    @Volatile
    internal var onRemembered: ((account: String, sender: String) -> Unit)? = null

    private fun key(
        account: String,
        group: String,
        sender: String,
    ) = "$account|$group|${sender.trim().lowercase()}"

    /** Records [sender] as an observed AI agent in [group] for [account] and notifies [onRemembered]. */
    fun remember(
        account: String,
        group: String,
        sender: String,
    ) {
        val normalizedSender = sender.trim().lowercase()
        synchronized(this) {
            agents += "$account|$group|$normalizedSender"
            while (agents.size > MAX_ENTRIES) agents.remove(agents.first())
        }
        if (account.isNotBlank() && normalizedSender.isNotBlank()) {
            onRemembered?.invoke(account, normalizedSender)
        }
    }

    /** Returns every sender account ID remembered for [account] in this process. */
    fun knownSenders(account: String): Set<String> {
        val prefix = "$account|"
        return synchronized(this) {
            agents.mapNotNullTo(LinkedHashSet()) { entry ->
                if (!entry.startsWith(prefix)) return@mapNotNullTo null
                entry.substringAfterLast('|').takeIf { it.isNotEmpty() }
            }
        }
    }

    /** Removes every in-memory sender entry belonging to [account]. */
    fun clearAccount(account: String) {
        val normalized = account.trim()
        if (normalized.isEmpty()) return
        removeAccounts { it == normalized }
    }

    /** Removes every in-memory sender entry whose trimmed account label satisfies [removeAccount]. */
    fun removeAccounts(removeAccount: (String) -> Boolean) {
        synchronized(this) {
            agents.removeAll { entry ->
                removeAccount(entry.substringBefore('|').trim())
            }
        }
    }

    fun isAgent(update: NotificationUpdateFfi): Boolean {
        val key = key(update.accountRef, update.groupIdHex, update.sender.accountIdHex)
        return synchronized(this) { key in agents }
    }

    fun clearForTest() = synchronized(this) { agents.clear() }
}

private const val PIN_SUFFIX_MARKER = "-pin-"
private const val REACTION_SUFFIX_MARKER = "-reaction"

/**
 * Tracks destructive channel-cleanup epochs under [UserEventNotificationGroup.mutationLock] so
 * in-flight channel writes that waited behind account sign-out, wipe, or local conversation
 * deletion cannot recreate a deleted private channel once they acquire the lock.
 */
internal object NotificationChannelWriteGuard {
    private val epoch = AtomicLong(0L)
    private val accountClearedAt = ConcurrentHashMap<String, Long>()
    private val shortcutClearedAt = ConcurrentHashMap<String, Long>()

    @Volatile
    private var allClearedAt: Long = 0L

    /** Captures the cleanup epoch before a channel write suspends or waits on the platform lock. */
    fun captureEpoch(): Long = epoch.get()

    /** Records an account-wide channel cleanup while [UserEventNotificationGroup.mutationLock] is held. */
    fun recordAccountCleanup(
        accountRef: String?,
        includeUnscopedLegacy: Boolean,
        shortcutIds: Collection<String> = emptySet(),
    ) {
        val clearedAt = epoch.incrementAndGet()
        if (includeUnscopedLegacy) {
            allClearedAt = clearedAt
        }
        channelOwnerAccountHash(accountRef)?.let { key -> accountClearedAt[key] = clearedAt }
        shortcutIds.forEach { shortcutId ->
            shortcutClearedAt[shortcutId] = clearedAt
            shortcutClearedAt[canonicalConversationShortcutId(shortcutId)] = clearedAt
        }
    }

    /** Records a conversation-scoped channel cleanup while [UserEventNotificationGroup.mutationLock] is held. */
    fun recordConversationCleanup(shortcutIds: Collection<String>) {
        val clearedAt = epoch.incrementAndGet()
        shortcutIds.forEach { shortcutId ->
            shortcutClearedAt[shortcutId] = clearedAt
            shortcutClearedAt[canonicalConversationShortcutId(shortcutId)] = clearedAt
        }
    }

    /**
     * Returns true when no destructive cleanup for [accountRef] or [conversationShortcutId] ran
     * after [capturedEpoch]. Called inside [UserEventNotificationGroup.mutationLock].
     */
    fun isCurrent(
        capturedEpoch: Long,
        accountRef: String? = null,
        conversationShortcutId: String? = null,
    ): Boolean {
        val accountCleared = channelOwnerAccountHash(accountRef)?.let { accountClearedAt[it] } ?: 0L
        val shortcutCleared =
            conversationShortcutId?.let { shortcutId ->
                maxOf(
                    shortcutClearedAt[shortcutId] ?: 0L,
                    shortcutClearedAt[canonicalConversationShortcutId(shortcutId)] ?: 0L,
                )
            } ?: 0L
        val latestCleanup = maxOf(allClearedAt, accountCleared, shortcutCleared)
        return capturedEpoch >= latestCleanup
    }
}

/**
 * Returns the canonical SHA-256 owner key for [accountRef], rejecting blank or untrimmed values so
 * profile-channel prefixes and conversation-channel owner records enforce the same rule.
 */
internal fun channelOwnerAccountHash(accountRef: String?): String? {
    val canonical = accountRef?.takeIf { it.isNotBlank() && it == it.trim() }
    return canonical?.let(::sha256Hex)
}

/** Strips pinned and reaction suffixes to yield the canonical conversation shortcut id. */
internal fun canonicalConversationShortcutId(shortcutId: String): String {
    val unpinned = shortcutId.substringBefore(PIN_SUFFIX_MARKER)
    return unpinned.removeSuffix(REACTION_SUFFIX_MARKER)
}

/**
 * Expands a dynamic, reaction, or pinned shortcut id to every conversation shortcut id variant
 * (`<canonical>` and `<canonical>-reaction`, plus the input itself) a `:conv:` channel can carry.
 */
internal fun channelShortcutIdsFromShortcutId(shortcutId: String): List<String> {
    if (!isConversationShortcutId(shortcutId)) return emptyList()
    val canonical = canonicalConversationShortcutId(shortcutId)
    return listOf(shortcutId, canonical, "$canonical$REACTION_SUFFIX_MARKER").distinct()
}

/**
 * Expands known [groupIds] for [accountRef] into their canonical and `-reaction` conversation
 * shortcut ids, covering both exact and lowercased group ids for upgrade-era channels.
 */
internal fun groupChannelShortcutIds(
    accountRef: String,
    groupIds: Collection<String>,
): Set<String> =
    buildSet {
        groupIds.forEach { rawGroupId ->
            val trimmed = rawGroupId.trim()
            if (trimmed.isNotEmpty()) {
                val variants = listOf(trimmed, trimmed.lowercase(Locale.ROOT)).distinct()
                variants.forEach { groupId ->
                    conversationShortcutId(accountRef, groupId)?.let(::add)
                    reactionConversationShortcutId(accountRef, groupId)?.let(::add)
                }
            }
        }
    }
