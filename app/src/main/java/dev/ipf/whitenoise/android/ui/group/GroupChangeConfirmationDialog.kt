package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.GroupChangeCaution
import dev.ipf.whitenoise.android.state.GroupChangeConfirmation
import dev.ipf.whitenoise.android.state.GroupChangeTarget
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.ownsGroupChange
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.chats.newchat.reviewMemberPublicName
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes

/**
 * Asks whether to wait or let one refused group change through (#3289). The user already reviewed the change, so the
 * question only names it: the chat it is for, because the question can outlive the screen that started it, and the
 * action with the people it affects. Continuing is the risky choice, so it takes the error role, and dismissing the
 * dialog waits. When a relay refused an earlier change for good, waiting cannot help, so the dismiss action reads
 * Cancel.
 */
@Suppress("FunctionNaming")
@Composable
// Keep the confirmation copy and guarded terminal action in the same dialog declaration.
internal fun GroupChangeConfirmationDialog(
    question: GroupChangeConfirmation,
    appState: WhiteNoiseAppState? = null,
) {
    val refused = question.caution == GroupChangeCaution.Undelivered && question.target.commitRefused
    val (title, message, confirm) = groupChangeConfirmationText(question.caution, question.invite, refused)
    ConfirmDialog(
        ownerKey = question,
        title = stringResource(title),
        message = stringResource(message),
        confirmLabel = stringResource(confirm),
        onConfirm = {
            if (appState == null || appState.groupChangeConfirmations.pending === question) {
                question.answer(proceed = appState?.ownsGroupChange(question.target) != false)
            }
        },
        onDismiss = { question.answer(proceed = false) },
        destructive = true,
        dismissLabel = stringResource(if (refused) R.string.cancel else R.string.group_change_wait),
        identity = { GroupChangeSummary(question.target, appState) },
    )
}

/** One row naming the change: the chat beside its avatar, then the action and the people it affects. */
@Composable
@Suppress("FunctionNaming")
private fun GroupChangeSummary(
    target: GroupChangeTarget,
    appState: WhiteNoiseAppState?,
) {
    val chat = target.title.orEmpty()
    val action = target.actionLabel?.let { stringResource(it) }
    val people = groupChangePeople(target.affectedMemberIds, appState)
    val detail =
        when {
            target.retentionSeconds != null ->
                stringResource(
                    R.string.disappearing_confirm_message,
                    disappearingMessagesLabel(target.retentionSeconds),
                )
            action != null && people != null ->
                stringResource(R.string.group_change_question_action_people, action, people)
            else -> action ?: people
        }
    Row(
        Modifier.fillMaxWidth().testTag(GROUP_CHANGE_TARGET_TAG),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(chat, target.groupIdHex, WhiteNoiseSizes.AvatarCompact)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (chat.isNotBlank()) EmojiLabel(chat, style = MaterialTheme.typography.titleSmall)
            detail?.let {
                EmojiLabel(
                    it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** The affected people by public name (or short npub), the first few named and the rest counted; null for none. */
@Composable
private fun groupChangePeople(
    memberIds: List<String>,
    appState: WhiteNoiseAppState?,
): String? {
    val revision = appState?.profileRevisionForCompose
    val names =
        remember(appState, memberIds, revision) {
            memberIds.take(GROUP_CHANGE_NAMED_PEOPLE).mapNotNull { id ->
                val profile = appState?.userProfile(id)
                reviewMemberPublicName(profile?.name)
                    ?: reviewMemberPublicName(profile?.displayName)
                    ?: appState
                        ?.npubForDisplay(id)
                        ?.takeIf(String::isNotBlank)
                        ?.let { IdentityFormatter.short(it, prefix = 10, suffix = 4) }
            }
        }
    val more = memberIds.size - names.size
    // Fail closed: members without a name or npub join the count, or are left out when none resolves; never raw hex.
    return when {
        names.isEmpty() -> null
        more > 0 ->
            pluralStringResource(R.plurals.group_change_question_more_people, more, names.joinToString(", "), more)
        else -> names.joinToString(", ")
    }
}

/** People the summary names before counting the rest. */
private const val GROUP_CHANGE_NAMED_PEOPLE = 3

/** Test tag of the chat name a group-change question is about. */
internal const val GROUP_CHANGE_TARGET_TAG = "group.change.target"

/**
 * The title, message and continue label for [caution], with MDK's stronger wording when inviting, and the lasting
 * refusal's wording when [refused] says a relay refused an earlier change for good.
 */
internal fun groupChangeConfirmationText(
    caution: GroupChangeCaution,
    invite: Boolean,
    refused: Boolean = false,
): Triple<Int, Int, Int> =
    when (caution) {
        GroupChangeCaution.CatchingUp ->
            if (invite) {
                Triple(
                    R.string.group_change_catching_up_title,
                    R.string.group_change_catching_up_invite_message,
                    R.string.group_change_invite_anyway,
                )
            } else {
                Triple(
                    R.string.group_change_catching_up_title,
                    R.string.group_change_catching_up_message,
                    R.string.group_change_continue_anyway,
                )
            }
        GroupChangeCaution.Undelivered ->
            if (refused) {
                Triple(
                    R.string.group_change_refused_title,
                    R.string.group_change_refused_message,
                    R.string.group_change_continue_anyway,
                )
            } else {
                Triple(
                    R.string.group_change_undelivered_title,
                    R.string.group_change_undelivered_message,
                    R.string.group_change_continue_anyway,
                )
            }
    }
