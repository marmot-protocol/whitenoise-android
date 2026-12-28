package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ProfileGroupInvitePhase
import dev.ipf.whitenoise.android.state.ProfileGroupInviteProgress
import dev.ipf.whitenoise.android.state.ProfileGroupInviteResult
import dev.ipf.whitenoise.android.state.ProfileGroupInviteSnapshot
import dev.ipf.whitenoise.android.state.ProfileGroupInvites
import dev.ipf.whitenoise.android.state.singleInviteTitle
import dev.ipf.whitenoise.android.state.weakerAcceptanceDetail
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.CheckCircle
import dev.ipf.whitenoise.android.ui.theme.Dimens

internal const val PROFILE_GROUP_INVITE_STATUS_TEST_TAG = "profile-group-invite-status"
private val INVITE_DETAILS_LIST_MAX_HEIGHT = 280.dp

/** Observes destination updates inside the status UI, independently of navigation. */
@Composable
@Suppress("FunctionNaming")
internal fun ProfileGroupInviteStatusHost(
    owner: ProfileGroupInvites,
    padStatusBars: Boolean = true,
) {
    val snapshot by owner.state.collectAsState()
    val current = snapshot?.takeIf { owner.isVisible(it.id) } ?: return
    val id = current.id
    val attempt = current.attempt
    ProfileGroupInviteStatus(
        snapshot = current,
        onCancel = { owner.cancel(id) },
        onRetry = { owner.retry(id) },
        onDismiss = { owner.dismiss(id, attempt) },
        padStatusBars = padStatusBars,
    )
}

/** Non-modal progress for a profile invite and the outcome of each reviewed destination. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun ProfileGroupInviteStatus(
    snapshot: ProfileGroupInviteSnapshot,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    padStatusBars: Boolean = true,
) {
    val finished =
        snapshot.groups.count { group ->
            group.result != ProfileGroupInviteResult.Pending && group.result != ProfileGroupInviteResult.Adding
        }
    val showBatchAcceptanceNotes =
        snapshot.isTerminal &&
            snapshot.groups.size > 1 &&
            snapshot.groups.all { it.result is ProfileGroupInviteResult.Accepted }
    key(snapshot.id) {
        BackgroundOperationStatus(
            summary =
                BackgroundOperationSummary(
                    title = profileGroupInviteSummary(snapshot),
                    testTag = PROFILE_GROUP_INVITE_STATUS_TEST_TAG,
                    progress = if (snapshot.isTerminal) null else finished.toFloat() / snapshot.groups.size,
                    detail = profileGroupInviteDetail(snapshot),
                    count = if (snapshot.isTerminal) null else "$finished/${snapshot.groups.size}",
                    maxTitleLines = 2,
                    maxDetailLines = if (showBatchAcceptanceNotes) Int.MAX_VALUE else 1,
                ),
            actions =
                BackgroundOperationActions(
                    cancel = onCancel.takeIf { snapshot.phase == ProfileGroupInvitePhase.Running },
                    retry = onRetry.takeIf { snapshot.canRetry },
                    dismiss = onDismiss.takeIf { snapshot.isTerminal },
                ),
            modifier = modifier,
            padStatusBars = padStatusBars,
            icon = { ProfileGroupInviteStatusIcon(snapshot) },
            details = { ProfileGroupInviteDetails(snapshot) },
        )
    }
}

/** Keeps selected Wait and definitive failures distinct in the terminal summary. */
@Composable
private fun profileGroupInviteSummary(snapshot: ProfileGroupInviteSnapshot): String {
    val failed = snapshot.groups.count { it.result is ProfileGroupInviteResult.Failed }
    val waited = snapshot.groups.count { it.result == ProfileGroupInviteResult.Waited }
    val recipient = snapshot.recipientName
    return when {
        snapshot.phase == ProfileGroupInvitePhase.Running ->
            stringResource(R.string.profile_group_invite_adding_person, recipient)
        snapshot.phase == ProfileGroupInvitePhase.Cancelling ->
            stringResource(R.string.profile_group_invite_stopping)
        failed > 0 -> pluralStringResource(R.plurals.profile_group_invite_summary_failed, failed, failed)
        snapshot.phase == ProfileGroupInvitePhase.Cancelled ->
            stringResource(R.string.profile_group_invite_cancelled)
        waited > 0 -> pluralStringResource(R.plurals.profile_group_invite_summary_skipped, waited, waited)
        snapshot.groups.size == 1 -> {
            val accepted = snapshot.groups.single().result as? ProfileGroupInviteResult.Accepted
            stringResource(
                accepted?.acceptance?.singleInviteTitle() ?: R.string.toast_invitations_started_for_groups,
            )
        }
        else -> stringResource(R.string.toast_invitations_started_for_groups)
    }
}

/** Names the active group while running, failed or skipped groups on partial finish, or weaker acceptance. */
@Composable
private fun profileGroupInviteDetail(snapshot: ProfileGroupInviteSnapshot): String? =
    when (snapshot.phase) {
        ProfileGroupInvitePhase.Running -> {
            val active = snapshot.groups.firstOrNull { it.result == ProfileGroupInviteResult.Adding }
            active?.target?.title
        }
        ProfileGroupInvitePhase.Cancelling -> null
        ProfileGroupInvitePhase.Cancelled,
        ProfileGroupInvitePhase.Finished,
        -> terminalProfileGroupInviteDetail(snapshot)
    }

/** Resolves the terminal subtitle so named failures and skipped destinations appear directly in the strip. */
@Composable
private fun terminalProfileGroupInviteDetail(snapshot: ProfileGroupInviteSnapshot): String? {
    val failed = snapshot.groups.filter { it.result is ProfileGroupInviteResult.Failed }
    val waited = snapshot.groups.filter { it.result == ProfileGroupInviteResult.Waited }
    return when {
        failed.isNotEmpty() -> {
            val failedNames = failed.joinToString(", ") { it.target.title }
            if (waited.isNotEmpty()) {
                val skipped =
                    pluralStringResource(R.plurals.profile_group_invite_skipped_short, waited.size, waited.size)
                "$failedNames · $skipped"
            } else {
                failedNames
            }
        }
        snapshot.phase == ProfileGroupInvitePhase.Cancelled -> null
        waited.isNotEmpty() -> waited.joinToString(", ") { it.target.title }
        snapshot.groups.size == 1 -> {
            val single = snapshot.groups.single()
            single.target.title
        }
        else -> {
            val acceptances =
                snapshot.groups.mapNotNull { (it.result as? ProfileGroupInviteResult.Accepted)?.acceptance }
            acceptances.weakerAcceptanceDetail()?.resolve(LocalContext.current)
        }
    }
}

/** Distinguishes active progress, clean completion, failure, and cancellation with the shared status iconography. */
@Composable
@Suppress("FunctionNaming")
private fun ProfileGroupInviteStatusIcon(snapshot: ProfileGroupInviteSnapshot) {
    val cleanFinish =
        snapshot.phase == ProfileGroupInvitePhase.Finished &&
            snapshot.groups.all { it.result is ProfileGroupInviteResult.Accepted }
    if (cleanFinish) {
        Icon(
            imageVector = Icons.Default.CheckCircle,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        return
    }
    val drawable =
        when {
            snapshot.canRetry -> R.drawable.ic_error
            snapshot.phase == ProfileGroupInvitePhase.Cancelled -> R.drawable.ic_close
            else -> R.drawable.ic_group_add
        }
    val tint =
        when (drawable) {
            R.drawable.ic_close -> MaterialTheme.colorScheme.onSurfaceVariant
            R.drawable.ic_error -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.primary
        }
    Icon(painterResource(drawable), contentDescription = null, modifier = Modifier.size(20.dp), tint = tint)
}

/** Lists the originally reviewed destinations, even when only some of them are being retried. */
@Composable
@Suppress("FunctionNaming")
internal fun ProfileGroupInviteDetails(snapshot: ProfileGroupInviteSnapshot) {
    Column(
        modifier = Modifier.padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        EmojiLabel(
            text = stringResource(R.string.profile_group_invite_details_title, snapshot.recipientName),
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(horizontal = Dimens.spaceLg),
        )
        WhiteNoiseLazyColumn(Modifier.fillMaxWidth().heightIn(max = INVITE_DETAILS_LIST_MAX_HEIGHT)) {
            items(snapshot.groups, key = { it.target.groupIdHex }) { group ->
                ProfileGroupInviteResultRow(group)
            }
        }
    }
}

/** Presents the native acceptance and reviewed role, with the original guidance when this destination fails. */
@Composable
@Suppress("FunctionNaming")
private fun ProfileGroupInviteResultRow(group: ProfileGroupInviteProgress) {
    val result = group.result
    val status =
        when (result) {
            ProfileGroupInviteResult.Pending -> stringResource(R.string.profile_group_invite_pending)
            ProfileGroupInviteResult.Adding -> stringResource(R.string.profile_group_invite_adding)
            is ProfileGroupInviteResult.Accepted -> stringResource(result.acceptance.singleInviteTitle())
            ProfileGroupInviteResult.Waited, ProfileGroupInviteResult.Unanswered ->
                stringResource(R.string.profile_group_invite_waited)
            is ProfileGroupInviteResult.Failed -> stringResource(R.string.profile_group_invite_failed)
            ProfileGroupInviteResult.Cancelled -> stringResource(R.string.forward_cancelled)
        }
    val roleStatus =
        if (group.target.makeAdmin) {
            stringResource(R.string.profile_group_invite_admin_status, status)
        } else {
            status
        }
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceLg, vertical = Dimens.spaceSm),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        EmojiLabel(group.target.title, style = MaterialTheme.typography.bodyMedium)
        Text(
            text = roleStatus,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (result is ProfileGroupInviteResult.Failed) {
            Text(result.error.message.resolve(LocalContext.current), style = MaterialTheme.typography.bodySmall)
            val copier = rememberClipboardCopier()
            val label = stringResource(R.string.profile_group_invite_copy_report)
            TextButton(
                onClick = { copier.copy(result.error.report, label) },
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 8.dp),
            ) { Text(label) }
        }
    }
}
