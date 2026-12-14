package dev.ipf.whitenoise.android.notifications

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatUpgradeResources
import dev.ipf.whitenoise.android.state.appStateDebug

/**
 * Per-conversation notification channels linked via [NotificationChannel.setConversationId].
 * Creating one lets Android expose per-conversation sound / vibration / importance controls, and a
 * notification carrying the matching shortcut id + channel id is treated as a conversation.
 * Ordinary messages always use a conversation child; mentions, reactions, and invites inherit their
 * stable global channel until customized. The id is deterministic so legacy children, the post path,
 * and settings deep links all resolve the same user-owned channel. Requires API 30 (the app's minSdk).
 */
object ConversationNotificationChannels {
    private const val CONVERSATION_CHANNEL_INFIX = "conv"

    /**
     * Stable id for the conversation child of [parentChannelId]. Derived, not stored, so it is
     * reproducible without any lookup; the shortcut id is already a bounded hash, so the composite
     * stays within the OS channel-id length limit.
     */
    fun conversationChannelId(
        parentChannelId: String,
        conversationShortcutId: String,
        vibrationPattern: ConversationVibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
    ): String {
        val base = "$parentChannelId:$CONVERSATION_CHANNEL_INFIX:$conversationShortcutId"
        return if (vibrationPattern == ConversationVibrationPattern.SYSTEM_DEFAULT) {
            base
        } else {
            "$base:vibration:${vibrationPattern.channelToken}"
        }
    }

    /**
     * The default parent for callers that want the conversation's ordinary message settings.
     * Typed settings rows pass their parent explicitly.
     */
    fun primaryMessageParent(isDm: Boolean): NotificationChannelSpec =
        if (isDm) NotificationChannelSpec.DIRECT_MESSAGES else NotificationChannelSpec.GROUP_MESSAGES

    /** Reads the active channel back from Android, including OS-side edits. */
    fun effectiveVibration(
        context: Context,
        conversationShortcutId: String,
        isDm: Boolean,
        selectedPattern: ConversationVibrationPattern,
    ): EffectiveConversationVibration {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channelId = conversationChannelId(primaryMessageParent(isDm).id, conversationShortcutId, selectedPattern)
        val channel = manager?.getNotificationChannel(channelId)
        return when {
            channel == null ->
                EffectiveConversationVibration(selectedPattern, enabled = true, overriddenByAndroid = false)
            !channel.shouldVibrate() ->
                EffectiveConversationVibration(pattern = null, enabled = false, overriddenByAndroid = true)
            selectedPattern == ConversationVibrationPattern.SYSTEM_DEFAULT &&
                channel.matchesParentVibration(manager, primaryMessageParent(isDm).id) ->
                EffectiveConversationVibration(selectedPattern, enabled = true, overriddenByAndroid = false)
            else -> {
                val effectivePattern = channel.recognizedVibrationPattern()
                EffectiveConversationVibration(
                    pattern = effectivePattern,
                    enabled = true,
                    overriddenByAndroid = effectivePattern != selectedPattern,
                )
            }
        }
    }

    /**
     * Every notification type that can be scoped to a conversation, so each chat can expose independent
     * native sound, vibration, and importance controls per type.
     */
    fun relevantParents(isDm: Boolean): List<NotificationChannelSpec> =
        listOf(
            primaryMessageParent(isDm),
            NotificationChannelSpec.MENTIONS,
            NotificationChannelSpec.REACTIONS,
            NotificationChannelSpec.INVITES,
        )

    /**
     * Creates only the required ordinary-message child. Optional event children are provisioned lazily
     * by [ConversationNotificationRouting].
     */
    fun ensureConversationChannels(
        context: Context,
        conversationShortcutId: String,
        isDm: Boolean,
        conversationTitle: String? = null,
        primaryVibrationPattern: ConversationVibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
        sourceVibrationPattern: ConversationVibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
    ) {
        ensureConversationChannel(
            context = context,
            parentChannelId = primaryMessageParent(isDm).id,
            conversationShortcutId = conversationShortcutId,
            conversationTitle = conversationTitle,
            vibrationPattern = primaryVibrationPattern,
            sourceVibrationPattern = sourceVibrationPattern,
        )
    }

    /**
     * Ensures the conversation channel for a single [parentChannelId] exists, records account ownership
     * under [UserEventNotificationGroup.mutationLock] when [accountRef] is supplied, and returns its id,
     * or null when the parent channel is missing (nothing to clone).
     */
    @Suppress("LongParameterList") // Optional channel metadata, owner scope, and lock-guarded write check.
    fun ensureConversationChannel(
        context: Context,
        parentChannelId: String,
        conversationShortcutId: String,
        conversationTitle: String? = null,
        vibrationPattern: ConversationVibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
        sourceVibrationPattern: ConversationVibrationPattern = ConversationVibrationPattern.SYSTEM_DEFAULT,
        accountRef: String? = null,
        groupIdHex: String? = null,
        isWriteAllowed: () -> Boolean = { true },
    ): String? {
        val writeEpoch = NotificationChannelWriteGuard.captureEpoch()
        val manager = context.getSystemService(NotificationManager::class.java) ?: return null
        val parentSpec = NotificationChannelSpec.entries.firstOrNull { it.id == parentChannelId }
        val baseName = parentSpec?.let { NotificationChannels.baseName(context, it) }
        val usesCustomScope = parentSpec?.conversationPolicy == ConversationChannelPolicy.GLOBAL_UNTIL_OVERRIDE
        val displayTitle = conversationTitle?.let { context.emojiPlainText(it) }
        val (customDisplayName, customDescription) =
            customChannelLabels(context, usesCustomScope, displayTitle, baseName)
        return synchronized(UserEventNotificationGroup.mutationLock) {
            val writeCurrent =
                NotificationChannelWriteGuard.isCurrent(writeEpoch, accountRef, conversationShortcutId)
            if (!isWriteAllowed() || !writeCurrent) return@synchronized null
            val previews = NotificationPreviewPreferences.mode(context).showsNames
            val genericName = context.getString(R.string.app_name)
            val genericDescription = context.getString(R.string.notification_hidden_content)
            ensureConversationChannel(
                manager = manager,
                parentChannelId = parentChannelId,
                conversationShortcutId = conversationShortcutId,
                conversationTitle = if (previews) displayTitle else genericName,
                vibrationPattern = vibrationPattern,
                sourceVibrationPattern = sourceVibrationPattern,
                baseName = baseName,
                usesCustomScope = usesCustomScope,
                customDisplayName = if (previews) customDisplayName else baseName,
                customDescription = if (previews) customDescription else genericDescription,
                beforeCreate = {
                    // Only the caller knows the id behind Android's one-way shortcut hash.
                    if (accountRef != null && groupIdHex != null) {
                        runCatching {
                            ChatUpgradeResources(context).remember(accountRef, listOf(groupIdHex), isWriteAllowed)
                        }.onFailure { appStateDebug(it) { "channel upgrade inventory unavailable" } }
                    }
                },
            )?.also {
                recordConversationChannelOwner(context, accountRef, conversationShortcutId)
            }
        }
    }

    @Suppress("LongParameterList")
    /**
     * Creates or refreshes the `:conv:` child of [parentChannelId] for [vibrationPattern], cloning the
     * parent's or previous child's alerting settings on first creation, and returns its id, or null when
     * the parent channel is missing.
     */
    private fun ensureConversationChannel(
        manager: NotificationManager,
        parentChannelId: String,
        conversationShortcutId: String,
        conversationTitle: String?,
        vibrationPattern: ConversationVibrationPattern,
        sourceVibrationPattern: ConversationVibrationPattern,
        baseName: String?,
        usesCustomScope: Boolean,
        customDisplayName: String?,
        customDescription: String?,
        beforeCreate: () -> Unit,
    ): String? {
        val conversationChannelId = conversationChannelId(parentChannelId, conversationShortcutId, vibrationPattern)
        val parent = manager.getNotificationChannel(parentChannelId) ?: return null
        val displayName =
            customDisplayName ?: conversationChannelDisplayName(baseName ?: parent.name, conversationTitle)
        val displayDescription = customDescription ?: parent.description
        val existing = manager.getNotificationChannel(conversationChannelId)
        if (existing != null) {
            // Android permits an app to refresh a channel's user-visible name while retaining every
            // user-controlled alerting override. This upgrades channels created before profile/group metadata
            // resolved; a title-less notification post must not undo that upgrade after a process restart.
            var republish = false
            if (!conversationTitle.isNullOrBlank() && existing.name.toString() != displayName.toString()) {
                existing.name = displayName
                republish = true
            }
            val refreshDescription =
                shouldRefreshDescription(existing.description, displayDescription, usesCustomScope, conversationTitle)
            if (refreshDescription) {
                existing.description = displayDescription
                republish = true
            }
            if (shouldDowngradeImportance(existing, parent)) {
                existing.importance = parent.importance
                republish = true
            }
            if (republish) manager.createNotificationChannel(existing)
        } else {
            // A channel's alert behavior is immutable after creation. Custom choices therefore get one of
            // three bounded, deterministic channel versions. Clone the previously active child when
            // available so sound, importance, lights, badge, and other effective OS choices carry over;
            // never delete the old child during routine preference changes or resets, because that would
            // erase its user-owned settings and any notification still routed through it. Destructive
            // deletion of `:conv:` channels is reserved for account Sign Out / Sign Out & Wipe and local
            // conversation deletion.
            val source =
                manager.getNotificationChannel(
                    conversationChannelId(parentChannelId, conversationShortcutId, sourceVibrationPattern),
                ) ?: manager.getNotificationChannel(
                    conversationChannelId(parentChannelId, conversationShortcutId),
                ) ?: parent
            val created =
                NotificationChannel(conversationChannelId, displayName, source.importance).apply {
                    setConversationId(parentChannelId, conversationShortcutId)
                    description = displayDescription
                    copyAlertingFrom(source, parent, vibrationPattern)
                }
            beforeCreate()
            manager.createNotificationChannel(created)
        }
        return conversationChannelId
    }

    /**
     * Android only re-applies importance on an existing channel when the new value is strictly lower and
     * the user has never set it themselves; every other field of the update is discarded. Mirroring that
     * rule keeps a lowered parent default propagating to untouched conversation children while a
     * customised child is left exactly as the user left it.
     */
    internal fun shouldDowngradeImportance(
        existing: NotificationChannel,
        parent: NotificationChannel,
    ): Boolean = !existing.hasUserSetImportance() && parent.importance < existing.importance

    internal fun conversationChannelDisplayName(
        parentName: CharSequence,
        conversationTitle: String?,
    ): CharSequence =
        conversationTitle
            ?.trim()
            ?.takeIf(String::isNotEmpty)
            ?.let { "$it · $parentName" }
            ?: parentName

    private fun shouldRefreshDescription(
        existing: String?,
        updated: String?,
        usesCustomScope: Boolean,
        conversationTitle: String?,
    ): Boolean =
        updated != null &&
            existing != updated &&
            (!usesCustomScope || !conversationTitle.isNullOrBlank() || existing == null)
}

/**
 * Clones alerting defaults from [source] onto this new channel while preserving [parent] default vibration.
 * The user can then diverge per conversation from the OS settings without affecting the parent or its
 * other conversations.
 */
internal fun NotificationChannel.copyAlertingFrom(
    source: NotificationChannel,
    parent: NotificationChannel,
    vibrationPattern: ConversationVibrationPattern,
) {
    setShowBadge(source.canShowBadge())
    setSound(source.sound, source.audioAttributes)
    enableLights(source.shouldShowLights())
    lightColor = source.lightColor
    setAllowBubbles(source.canBubble())
    lockscreenVisibility = source.lockscreenVisibility
    // Preserve an effective DND bypass when the OS grants this app policy access. Without that special
    // access Android ignores the request, but the old channel remains intact and is never deleted.
    if (source.canBypassDnd()) runCatching { setBypassDnd(true) }
    if (vibrationPattern == ConversationVibrationPattern.SYSTEM_DEFAULT) {
        // Pattern first: `setVibrationPattern(null)` also turns vibration off (#1717).
        this.vibrationPattern = parent.vibrationPattern
        enableVibration(parent.shouldVibrate())
    } else {
        applyConversationVibration(this, vibrationPattern)
    }
}

/**
 * Returns the per-conversation channel name and description for a custom-scope parent with a
 * non-blank [conversationTitle], or a pair of nulls when the channel keeps the parent's labels.
 */
private fun customChannelLabels(
    context: Context,
    usesCustomScope: Boolean,
    conversationTitle: String?,
    baseName: String?,
): Pair<String?, String?> {
    val title = conversationTitle?.trim()
    if (!usesCustomScope || title.isNullOrEmpty() || baseName == null) return null to null
    val name = context.getString(R.string.notification_channel_custom_name, title, baseName)
    return name to context.getString(R.string.notification_channel_custom_description, baseName, title)
}

private fun NotificationChannel.matchesParentVibration(
    manager: NotificationManager,
    parentChannelId: String,
): Boolean {
    val parent = manager.getNotificationChannel(parentChannelId) ?: return false
    return parent.shouldVibrate() == shouldVibrate() &&
        nullableWaveformsEqual(parent.vibrationPattern, vibrationPattern)
}

internal fun NotificationChannel.recognizedVibrationPattern(): ConversationVibrationPattern? =
    vibrationPattern?.let { actual ->
        ConversationVibrationPattern.entries.firstOrNull { it.waveform?.contentEquals(actual) == true }
    }

private fun nullableWaveformsEqual(
    first: LongArray?,
    second: LongArray?,
): Boolean =
    when {
        first == null -> second == null
        second == null -> false
        else -> first.contentEquals(second)
    }

data class EffectiveConversationVibration(
    val pattern: ConversationVibrationPattern?,
    val enabled: Boolean,
    val overriddenByAndroid: Boolean,
)

/**
 * Applies a custom waveform through the newest portable channel API. The injectable [sdkInt] makes both
 * branches unit-testable; production uses Build.VERSION.SDK_INT, so the API-35 call stays guarded.
 */
@SuppressLint("NewApi")
internal fun applyConversationVibration(
    channel: NotificationChannel,
    pattern: ConversationVibrationPattern,
    sdkInt: Int = Build.VERSION.SDK_INT,
    vibrationEffectFactory: (LongArray) -> VibrationEffect? = { waveform ->
        VibrationEffect.createWaveform(waveform, -1)
    },
) {
    val waveform = pattern.waveform ?: return
    channel.enableVibration(true)
    if (sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        // These patterns use only timings, not device-specific primitives. If an OEM rejects effect
        // construction, retain the API-26 waveform path.
        val effect = runCatching { vibrationEffectFactory(waveform.copyOf()) }.getOrNull()
        if (effect != null) {
            channel.setVibrationEffect(effect)
            return
        }
    }
    channel.vibrationPattern = waveform.copyOf()
}
