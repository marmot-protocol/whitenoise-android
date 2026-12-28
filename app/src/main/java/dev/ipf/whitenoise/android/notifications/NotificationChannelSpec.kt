package dev.ipf.whitenoise.android.notifications

import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUpdateFfi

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

    /** Final answers to the local user's requests, with sound and vibration chosen in Android settings. */
    AGENT_COMPLETIONS(
        "agent_completions_v1",
        ChannelImportance.DEFAULT,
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
         *  - NEW_MESSAGE ending the user's turn -> agent completions, unless it mentions the local user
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
                        // The host remembers agent senders and final answers on intake; a mention still alerts
                        // as a mention.
                        agentAware && AgentCompletionRegistry.isCompletion(update) -> AGENT_COMPLETIONS
                        // A failed run needs the user back, so it alerts as the chat's own message does.
                        agentAware && !AgentFailureRegistry.isFailure(update) && AgentSenderRegistry.isAgent(update) ->
                            AGENT_REPLIES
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
