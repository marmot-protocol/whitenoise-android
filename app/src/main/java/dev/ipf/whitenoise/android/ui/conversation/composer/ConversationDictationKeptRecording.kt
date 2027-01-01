@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationComposerAccess
import dev.ipf.whitenoise.android.audio.ConversationDictationComposerPhase
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.canRetryComposerAudio
import dev.ipf.whitenoise.android.audio.discardComposerAudio
import dev.ipf.whitenoise.android.audio.retryComposerAudio
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.navigation.composerFabContent
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationAnchor
import dev.ipf.whitenoise.android.ui.theme.amoledSurfaceBorderStroke

internal const val DICTATION_KEPT_RECORDING_TAG = "dictation-kept-recording"

// The longest reason fits at doubled text size, and a short window still keeps its text field on screen.
private const val KEPT_RECORDING_TEXT_HEIGHT_DIVISOR = 3

/**
 * The composer's place for a dictation of this chat that was not transcribed: progress while it is retried, and
 * otherwise what went wrong with Retry and Discard. It is not modal, so typing, attachments and Send stay usable. Only
 * the recording whose card is here can be seen here: one that waits behind it or behind a new dictation cannot.
 */
@Composable
internal fun ComposerDictationRecovery(
    controller: ConversationDictationController?,
    accountRef: String?,
    groupIdHex: String?,
    recordingVoice: Boolean,
) {
    if (controller == null || recordingVoice) return
    if (accountRef == null || groupIdHex == null) return
    val owned = controller.isOwnedBy(accountRef, groupIdHex)
    if (owned && controller.completionControlsRequired) return
    val retrying = owned && controller.state !is ConversationDictationState.Failed
    val access =
        if (retrying) {
            controller.captureAccess(accountRef, groupIdHex)
        } else {
            controller.composerAccess(accountRef, groupIdHex)
        }
    val kept = access.phase == ConversationDictationComposerPhase.RemainingAudio
    if (!kept && !owned) return
    Box(Modifier.floatingDictationAnchor().composerFabContent()) {
        if (kept) {
            val sight = remember(controller, access.sessionId) { RecoveryCardSight() }
            access.sessionId?.let { RecoverySeenEffect(controller, it, sight) }
            ConversationDictationKeptRecordingNotice(
                access = access,
                retryEnabled = controller.canRetryComposerAudio(access),
                onRetry = { controller.retryComposerAudio(access) },
                onDiscard = { controller.discardComposerAudio(access) },
                sight = sight,
            )
        } else {
            ConversationDictationRecoveryStatus(access)
        }
    }
}

/**
 * Says why a recording was not transcribed, in wrapping text, and offers the only two things to do with it. [sight]
 * learns how much of that is on screen.
 */
@Composable
internal fun ConversationDictationKeptRecordingNotice(
    access: ConversationDictationComposerAccess,
    retryEnabled: Boolean,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
    sight: RecoveryCardSight = remember { RecoveryCardSight() },
) {
    val title = stringResource(R.string.dictation_recovery_title)
    val reason = dictationFailureLabel(access.failure ?: ConversationDictationFailure.Unknown)
    val textHeight =
        with(LocalDensity.current) {
            (LocalWindowInfo.current.containerSize.height / KEPT_RECORDING_TEXT_HEIGHT_DIVISOR).toDp()
        }
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.large,
        border = amoledSurfaceBorderStroke(),
        modifier =
            modifier
                .then(sight.follow(RecoveryCardPart.Card))
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .testTag(DICTATION_KEPT_RECORDING_TAG),
    ) {
        Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 4.dp)) {
            Column(
                Modifier
                    .heightIn(max = textHeight)
                    .fadingVerticalScroll()
                    .semantics(mergeDescendants = true) {
                        liveRegion = LiveRegionMode.Polite
                        if (sight.announceOnReturn) contentDescription = "$title. $reason"
                    },
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    reason,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            FlowRow(Modifier.align(Alignment.End)) {
                TextButton(onDiscard, sight.follow(RecoveryCardPart.Discard)) { Text(stringResource(R.string.discard)) }
                TextButton(onRetry, sight.follow(RecoveryCardPart.Retry), retryEnabled) {
                    Text(stringResource(R.string.retry))
                }
            }
        }
    }
}
