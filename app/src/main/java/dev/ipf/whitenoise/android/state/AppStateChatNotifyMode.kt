package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.ConversationAlertPreferences
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext

/** The categories a mentions-only chat keeps silent unless the user turned one on. */
private val nonMentionChannels = ConversationAlertPreferences.supportedChannels - NotificationChannelSpec.MENTIONS

/** Maps MDK's per-chat mode onto the host's display value. */
internal fun ChatNotificationModeFfi.toChatNotifyMode(): ChatNotifyMode =
    when (this) {
        ChatNotificationModeFfi.ALL -> ChatNotifyMode.ALL
        ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY -> ChatNotifyMode.MENTIONS_ONLY
    }

/**
 * Saves each unset non-mention category of one chat as off, so the chat keeps the quiet a mentions-only mode gave
 * it after MDK switches to All. Each write happens only while [mayWrite] allows it. Returns whether every choice
 * was saved.
 */
private fun ConversationAlertPreferences.pinMentionsOnlyDefaults(
    accountRef: String,
    groupIdHex: String,
    except: NotificationChannelSpec? = null,
    mayWrite: () -> Boolean = { true },
): Boolean =
    nonMentionChannels
        .filter { it != except && choice(accountRef, groupIdHex, it) == null }
        .all { setEnabled(accountRef, groupIdHex, it, false, mayWrite) }

/**
 * Moves every Android-stored All/Only-mentions choice into MDK's per-chat mode (#5283), for every account, including
 * a mentions-only choice a stopped category save still owes MDK.
 *
 * Only-mentions becomes MDK's direct-mentions-only, unless the user had turned on a non-mention category for that
 * chat: MDK would drop those messages, so the chat moves to All and its other non-mention categories are saved
 * off. MDK keeps this mode per device and never syncs it, so nothing else can have set it.
 * An entry leaves the Android store only after MDK reports the migrated mode, so a failed write, a
 * crash or an unknown account leaves it for the next launch, and a rerun writes the same value again. Each chat
 * waits for its turn behind a running save, and an entry that save already settled is skipped.
 */
internal suspend fun WhiteNoiseAppState.migrateLegacyNotifyModes() {
    chatMutePreferences.pendingModes().forEach { (accountRef, groupIdHex, legacy) ->
        chatMuteRepository.transition(accountRef, groupIdHex) {
            if (chatMutePreferences.pendingMode(accountRef, groupIdHex) == legacy) {
                migrateNotifyMode(accountRef, groupIdHex, legacy)
            }
        }
    }
}

/** Writes one chat's [legacy] choice to MDK as [migrateLegacyNotifyModes] describes, and drops it once MDK has it. */
private suspend fun WhiteNoiseAppState.migrateNotifyMode(
    accountRef: String,
    groupIdHex: String,
    legacy: ChatNotifyMode,
) {
    val target =
        when {
            legacy != ChatNotifyMode.MENTIONS_ONLY -> ChatNotificationModeFfi.ALL
            !hasEnabledNonMentionChoice(accountRef, groupIdHex) -> ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY
            else -> {
                val pinned =
                    withContext(Dispatchers.IO) {
                        conversationAlertPreferences.pinMentionsOnlyDefaults(accountRef, groupIdHex)
                    }
                if (!pinned) return
                ChatNotificationModeFfi.ALL
            }
        }
    if (chatMuteRepository.setMode(accountRef, groupIdHex, target).getOrNull()?.mode == target) {
        withContext(Dispatchers.IO) {
            chatMutePreferences.confirmNotifyModeMigrated(accountRef, groupIdHex, legacy)
        }
    }
}

/** Whether the user turned on a non-mention category for this chat. */
private fun WhiteNoiseAppState.hasEnabledNonMentionChoice(
    accountRef: String,
    groupIdHex: String,
): Boolean = nonMentionChannels.any { conversationAlertPreferences.choice(accountRef, groupIdHex, it) == true }

/**
 * The chat's notification mode for display: a choice still waiting to migrate, otherwise MDK's mode. Null when
 * MDK cannot be read.
 */
internal suspend fun WhiteNoiseAppState.conversationNotifyModeOrNull(
    accountRef: String,
    groupIdHex: String,
): ChatNotifyMode? =
    chatMutePreferences.pendingMode(accountRef, groupIdHex)?.takeIf { it == ChatNotifyMode.MENTIONS_ONLY }
        ?: chatMuteRepository
            .settings(accountRef, groupIdHex)
            .getOrNull()
            ?.mode
            ?.toChatNotifyMode()

/** The mode MDK last confirmed for this chat in this process, or null when none was written. */
internal fun WhiteNoiseAppState.lastWrittenNotifyMode(
    accountRef: String,
    groupIdHex: String,
): ChatNotifyMode? = chatMuteRepository.modeWrites.value[accountRef to groupIdHex]?.toChatNotifyMode()

/**
 * Saves one chat category choice for [accountRef] on the account-owned mutation scope, so leaving the screen that
 * asked for it cannot stop the save between MDK's mode write and the category write. The caller may stop waiting —
 * the save still finishes. Saves for one chat run one at a time in call order, from the mode read through the last
 * write or rollback, so a later tap never finishes first. A request made after the account or runtime changed is
 * refused, and once the account is signed out or wiped no further MDK or preference write happens, even after the
 * same label signs back in, while a plain switch to another account lets the save finish. A failure is reported
 * only while the account and runtime are still current. Returns whether the choice was saved.
 */
internal suspend fun WhiteNoiseAppState.saveAlertChoice(
    accountRef: String,
    groupIdHex: String,
    channel: NotificationChannelSpec,
    enabled: Boolean,
): Boolean {
    val runtime = runtimeGeneration
    val ownsSession = { activeAccountRef == accountRef && runtimeGeneration == runtime }
    val mayWrite = alertWriteFence(accountRef, runtime)
    if (!ownsSession() || !mayWrite()) return false
    // Undispatched, so the chat's queue is joined in call order before anything suspends.
    return mutationsScope
        .async(start = CoroutineStart.UNDISPATCHED) {
            chatMuteRepository
                .transition(accountRef, groupIdHex) {
                    writeAlertChoice(accountRef, groupIdHex, channel, enabled, mayWrite)
                }.also { saved ->
                    if (!saved && ownsSession() && mayWrite()) present(R.string.toast_notification_scope_update_failed)
                }
        }.await()
}

/**
 * Whether a save begun for [accountRef] under [runtime] may still write: the account is signed in and not being
 * signed out or wiped, it is still in the signing session the save began in (so signing the same label back in
 * does not revive it), the copy of it that was here when the save began is still on this device, and the runtime
 * was not wiped. Switching to another account does not stop the save.
 */
private fun WhiteNoiseAppState.alertWriteFence(
    accountRef: String,
    runtime: Int,
): () -> Boolean {
    val teardown = accountSession.teardownSuppression
    val session = teardown.signingSession(accountRef)
    val copy = accountSession.copyLifetimes.capture(accountRef)
    return {
        canStillSendMute(accountRef) &&
            teardown.signingSession(accountRef) == session &&
            accountSession.copyLifetimes.isCurrent(accountRef, copy) &&
            runtimeGeneration == runtime
    }
}

/**
 * Writes one chat category choice while [mayWrite] allows it. Turning on a non-mention category reads MDK's mode
 * first, and in a mentions-only chat it goes through [leaveMentionsOnly]. Returns false when any step fails, is
 * refused or the mode cannot be read.
 */
private suspend fun WhiteNoiseAppState.writeAlertChoice(
    accountRef: String,
    groupIdHex: String,
    channel: NotificationChannelSpec,
    enabled: Boolean,
    mayWrite: () -> Boolean,
): Boolean {
    val leavesMentionsOnly =
        enabled &&
            channel in nonMentionChannels &&
            (conversationNotifyModeOrNull(accountRef, groupIdHex) ?: return false) == ChatNotifyMode.MENTIONS_ONLY
    return if (leavesMentionsOnly) {
        leaveMentionsOnly(accountRef, groupIdHex, channel, mayWrite)
    } else {
        withContext(Dispatchers.IO) {
            conversationAlertPreferences.setEnabled(accountRef, groupIdHex, channel, enabled, mayWrite)
        }
    }
}

/**
 * Turns [channel] on in a mentions-only chat. It first records what MDK is owed if the save stops (the chat's choice
 * still waiting to migrate, otherwise mentions-only), saves the other unset non-mention categories off, moves MDK to
 * All, then saves [channel] on. If a step after MDK took All fails, MDK goes back to direct mentions only, so the
 * chat never keeps All without the category the user asked for, unless another non-mention category is on, which
 * All must keep delivering, as migration decides. The record leaves once MDK's mode matches the categories. If the
 * save stops before that (a refused or failed rollback, sign-out, a failed wipe or a crash), the record stays, so
 * the chat shows and filters as that choice, and the next launch's migration settles MDK from it and the categories.
 * Every write happens only while [mayWrite] allows it. Returns whether every step was confirmed.
 */
@Suppress("ReturnCount") // Each write must succeed before the next one runs.
private suspend fun WhiteNoiseAppState.leaveMentionsOnly(
    accountRef: String,
    groupIdHex: String,
    channel: NotificationChannelSpec,
    mayWrite: () -> Boolean,
): Boolean {
    val owed = chatMutePreferences.pendingMode(accountRef, groupIdHex) ?: ChatNotifyMode.MENTIONS_ONLY
    val prepared =
        withContext(Dispatchers.IO) {
            chatMutePreferences.keepPendingMode(accountRef, groupIdHex, owed, mayWrite) &&
                conversationAlertPreferences.pinMentionsOnlyDefaults(accountRef, groupIdHex, channel, mayWrite)
        }
    if (!prepared) return false
    val all = ChatNotificationModeFfi.ALL
    if (chatMuteRepository.setMode(accountRef, groupIdHex, all, mayWrite).getOrNull()?.mode != all) return false
    val saved =
        withContext(Dispatchers.IO) {
            conversationAlertPreferences.setEnabled(accountRef, groupIdHex, channel, true, mayWrite)
        }
    val onlyMentions = ChatNotificationModeFfi.DIRECT_MENTIONS_ONLY
    val settled =
        saved ||
            hasEnabledNonMentionChoice(accountRef, groupIdHex) ||
            chatMuteRepository.setMode(accountRef, groupIdHex, onlyMentions, mayWrite).getOrNull()?.mode == onlyMentions
    if (settled) {
        // Removing the record writes no account data back, so it needs no fence.
        withContext(Dispatchers.IO) { chatMutePreferences.confirmNotifyModeMigrated(accountRef, groupIdHex, owed) }
    }
    return saved
}
