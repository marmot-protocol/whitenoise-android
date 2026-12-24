package dev.ipf.whitenoise.android.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.Context
import androidx.annotation.StringRes
import dev.ipf.whitenoise.android.R

/**
 * Creates and maintains the per-type notification channels.
 *
 * Each [NotificationChannelSpec] becomes one OS channel so the user gets native
 * per-type controls (sound, vibration, importance, badge, lockscreen visibility,
 * DND bypass) from the system notification details — no in-app duplication of
 * those toggles. Muting a type is just setting its OS channel to "None".
 *
 * Android won't let an app rename or re-key a channel, so channel IDs are kept
 * stable once published.
 */
object NotificationChannels {
    internal const val GLOBAL_DEFAULTS_GROUP_ID = "global_notification_defaults"

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannelGroup(buildGroup(context))
        NotificationChannelSpec.entries.forEach { spec ->
            manager.createNotificationChannel(buildChannel(context, spec))
        }
    }

    /** Renames the global categories and their group after a language change, without creating a missing one. */
    internal fun renameExisting(
        context: Context,
        manager: NotificationManager,
    ) {
        val group = buildGroup(context)
        val groupName = manager.getNotificationChannelGroup(GLOBAL_DEFAULTS_GROUP_ID)?.name?.toString()
        if (groupName != null && groupName != group.name.toString()) manager.createNotificationChannelGroup(group)
        NotificationChannelSpec.entries.forEach { spec ->
            manager.renameChannel(
                spec.id,
                context.getString(spec.globalNameRes()),
                context.getString(spec.globalDescriptionRes()),
            )
        }
    }

    /** Builds the group that holds the global categories, named in the language of [context]. */
    private fun buildGroup(context: Context) =
        NotificationChannelGroup(
            GLOBAL_DEFAULTS_GROUP_ID,
            context.getString(R.string.notification_channel_group_global_defaults),
        )

    private fun buildChannel(
        context: Context,
        spec: NotificationChannelSpec,
    ): NotificationChannel =
        NotificationChannel(
            spec.id,
            context.getString(spec.globalNameRes()),
            spec.importance.toAndroidImportance(),
        ).apply {
            group = GLOBAL_DEFAULTS_GROUP_ID
            description = context.getString(spec.globalDescriptionRes())
            // Every channel stays private on the lockscreen so a redacted public
            // version is shown instead of the body. Only the message channels opt
            // into explicit vibration for a short single-pulse chat alert.
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            // A launcher dot is message-unread attention, not a generic signal
            // that any White Noise notification exists. Android freezes this
            // setting at first channel creation, so upgrades preserve every
            // existing/user-owned channel while fresh installs get the policy.
            setShowBadge(spec.launcherBadgeByDefault)
            when (spec) {
                NotificationChannelSpec.DIRECT_MESSAGES,
                NotificationChannelSpec.GROUP_MESSAGES,
                NotificationChannelSpec.MENTIONS,
                -> {
                    // Android retains existing channels unchanged; only new message channels get our tone.
                    setSound(NotificationTone.DING.uri(context), NotificationTone.audioAttributes)
                    enableVibration(true)
                    // Single ~150ms pulse instead of the OS-default double-buzz:
                    // a chat message is one event, not two. Applies only to
                    // fresh installs. Android freezes channel settings after
                    // creation, so existing users keep whatever they have. The
                    // leading 0 is the wait-before-buzz, 150 is the buzz length
                    // in ms — see #449.
                    vibrationPattern = longArrayOf(0L, 150L)
                }

                NotificationChannelSpec.REACTIONS,
                NotificationChannelSpec.AGENT_REPLIES,
                NotificationChannelSpec.INVITES,
                NotificationChannelSpec.GROUP_MEMBERSHIP,
                NotificationChannelSpec.APP_UPDATES,
                NotificationChannelSpec.SIGN_IN_REVIEW,
                NotificationChannelSpec.ACCOUNT_SECURITY,
                -> Unit

                NotificationChannelSpec.AGENT_COMPLETIONS,
                NotificationChannelSpec.USER_EVENT_SUMMARY,
                -> {
                    setSound(null, null)
                    enableVibration(false)
                }
            }
        }

    /** Resolves the category label in the locale of the supplied channel or preview context. */
    internal fun baseName(
        context: Context,
        spec: NotificationChannelSpec,
    ): String = context.getString(baseNameRes(spec))

    /**
     * Maps every category to the label shared by settings, previews and conversation channels.
     * Android's global channels use [globalNameRes] separately to retain their scope suffixes.
     */
    @StringRes
    internal fun baseNameRes(spec: NotificationChannelSpec): Int =
        when (spec) {
            NotificationChannelSpec.DIRECT_MESSAGES -> R.string.notification_channel_direct_messages
            NotificationChannelSpec.GROUP_MESSAGES -> R.string.notification_channel_group_messages
            NotificationChannelSpec.MENTIONS -> R.string.notification_channel_mentions
            NotificationChannelSpec.REACTIONS -> R.string.notification_channel_reactions
            NotificationChannelSpec.AGENT_REPLIES -> R.string.notification_channel_agent_replies
            NotificationChannelSpec.AGENT_COMPLETIONS -> R.string.notification_channel_agent_completions
            NotificationChannelSpec.INVITES -> R.string.notification_channel_invites
            NotificationChannelSpec.GROUP_MEMBERSHIP -> R.string.notification_channel_group_membership
            NotificationChannelSpec.APP_UPDATES -> R.string.notification_channel_app_updates
            NotificationChannelSpec.SIGN_IN_REVIEW -> R.string.sign_in_alert_badge_review
            NotificationChannelSpec.ACCOUNT_SECURITY -> R.string.notification_channel_account_security
            NotificationChannelSpec.USER_EVENT_SUMMARY -> R.string.notification_channel_summary
        }

    private fun NotificationChannelSpec.globalNameRes(): Int =
        when (this) {
            NotificationChannelSpec.DIRECT_MESSAGES -> R.string.notification_channel_direct_messages_default
            NotificationChannelSpec.GROUP_MESSAGES -> R.string.notification_channel_group_messages_default
            NotificationChannelSpec.MENTIONS -> R.string.notification_channel_mentions_default
            NotificationChannelSpec.REACTIONS -> R.string.notification_channel_reactions_default
            NotificationChannelSpec.AGENT_REPLIES -> R.string.notification_channel_agent_replies_default
            NotificationChannelSpec.AGENT_COMPLETIONS -> R.string.notification_channel_agent_completions
            NotificationChannelSpec.INVITES -> R.string.notification_channel_invites_default
            NotificationChannelSpec.GROUP_MEMBERSHIP -> R.string.notification_channel_group_membership_default
            NotificationChannelSpec.APP_UPDATES -> R.string.notification_channel_app_updates_global
            NotificationChannelSpec.SIGN_IN_REVIEW -> R.string.sign_in_alert_badge_review
            NotificationChannelSpec.ACCOUNT_SECURITY -> R.string.notification_channel_account_security_global
            NotificationChannelSpec.USER_EVENT_SUMMARY -> R.string.notification_channel_summary
        }

    private fun NotificationChannelSpec.globalDescriptionRes(): Int =
        when (this) {
            NotificationChannelSpec.DIRECT_MESSAGES -> R.string.notification_channel_direct_messages_default_description
            NotificationChannelSpec.GROUP_MESSAGES -> R.string.notification_channel_group_messages_default_description
            NotificationChannelSpec.MENTIONS -> R.string.notification_channel_mentions_default_description
            NotificationChannelSpec.REACTIONS -> R.string.notification_channel_reactions_default_description
            NotificationChannelSpec.AGENT_REPLIES -> R.string.notification_channel_agent_replies_default_description
            NotificationChannelSpec.AGENT_COMPLETIONS -> R.string.notification_channel_agent_completions_description
            NotificationChannelSpec.INVITES -> R.string.notification_channel_invites_default_description
            NotificationChannelSpec.GROUP_MEMBERSHIP ->
                R.string.notification_channel_group_membership_default_description
            NotificationChannelSpec.APP_UPDATES -> R.string.notification_channel_app_updates_global_description
            NotificationChannelSpec.SIGN_IN_REVIEW -> R.string.sign_in_alert_review_body
            NotificationChannelSpec.ACCOUNT_SECURITY ->
                R.string.notification_channel_account_security_global_description
            NotificationChannelSpec.USER_EVENT_SUMMARY -> R.string.notification_channel_summary_description
        }

    private fun ChannelImportance.toAndroidImportance(): Int =
        when (this) {
            ChannelImportance.HIGH -> NotificationManager.IMPORTANCE_HIGH
            ChannelImportance.DEFAULT -> NotificationManager.IMPORTANCE_DEFAULT
            ChannelImportance.LOW -> NotificationManager.IMPORTANCE_LOW
        }
}
