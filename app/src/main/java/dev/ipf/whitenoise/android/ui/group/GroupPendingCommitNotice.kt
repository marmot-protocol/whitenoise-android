@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupPendingCommitNoticeKind
import dev.ipf.whitenoise.android.state.GroupPendingCommitWatch
import dev.ipf.whitenoise.android.state.groupPendingCommitNotice
import dev.ipf.whitenoise.android.state.groupPendingCommitRevision
import dev.ipf.whitenoise.android.state.ownsGroupPendingCommitRead
import dev.ipf.whitenoise.android.state.readGroupPendingCommit
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCallout
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

internal const val GROUP_PENDING_COMMIT_TAG = "chat_info.group_pending_commit"

/** Follows a screen's owner only while STARTED, using each entry read as the revision baseline. */
@Composable
internal fun GroupPendingCommitNoticeHost(
    watch: GroupPendingCommitWatch,
    revision: Any,
    owned: Boolean,
    modifier: Modifier = Modifier,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentRevision by rememberUpdatedState(revision)
    DisposableEffect(watch) {
        onDispose { watch.clear() }
    }
    LaunchedEffect(watch, lifecycle, owned) {
        if (!owned) {
            watch.clear()
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Install the baseline before the initial read; only later edges need another read.
            launch(start = CoroutineStart.UNDISPATCHED) {
                snapshotFlow { currentRevision }.drop(1).collect { watch.requestRead() }
            }
            watch.follow()
        }
    }
    val notice = if (owned) groupPendingCommitNotice(watch.pending) else null
    notice?.let { GroupPendingCommitNotice(it, modifier) }
}

/** Gives each account, chat and runtime its own watcher rather than storing presentation state in the controller. */
@Composable
internal fun GroupPendingCommitNoticeHost(
    controller: ConversationController,
    modifier: Modifier = Modifier,
) {
    val account = controller.conversationAccountRef ?: return
    val groupId = controller.group.groupIdHex
    val runtime = controller.conversationRuntimeGeneration
    val watch =
        remember(controller, account, groupId, runtime) {
            GroupPendingCommitWatch(
                read = { controller.readGroupPendingCommit(account, groupId) },
                owns = { controller.ownsGroupPendingCommitRead(account, groupId, runtime) },
            )
        }
    GroupPendingCommitNoticeHost(
        watch = watch,
        revision = controller.groupPendingCommitRevision(),
        owned = controller.ownsGroupPendingCommitRead(account, groupId, runtime),
        modifier = modifier,
    )
}

/** One calm, merged live region explains the native state without actions or private routing details. */
@Composable
internal fun GroupPendingCommitNotice(
    kind: GroupPendingCommitNoticeKind,
    modifier: Modifier = Modifier,
) {
    val stuck = kind == GroupPendingCommitNoticeKind.Stuck
    WhiteNoiseCallout(
        title =
            stringResource(
                if (stuck) R.string.group_pending_commit_stuck_title else R.string.group_pending_commit_sending_title,
            ),
        text =
            stringResource(
                if (stuck) R.string.group_pending_commit_stuck_body else R.string.group_pending_commit_sending_body,
            ),
        icon = if (stuck) R.drawable.ic_warning else R.drawable.ic_schedule,
        modifier =
            modifier.testTag(GROUP_PENDING_COMMIT_TAG).semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
            },
    )
}
