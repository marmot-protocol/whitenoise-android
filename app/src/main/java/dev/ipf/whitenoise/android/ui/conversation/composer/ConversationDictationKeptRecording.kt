@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import android.view.accessibility.AccessibilityManager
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.ConversationDictationComposerAccess
import dev.ipf.whitenoise.android.audio.ConversationDictationComposerPhase
import dev.ipf.whitenoise.android.audio.ConversationDictationController
import dev.ipf.whitenoise.android.audio.ConversationDictationFailure
import dev.ipf.whitenoise.android.audio.ConversationDictationKey
import dev.ipf.whitenoise.android.audio.ConversationDictationState
import dev.ipf.whitenoise.android.audio.canRetryComposerAudio
import dev.ipf.whitenoise.android.audio.discardComposerAudio
import dev.ipf.whitenoise.android.audio.onRecoveriesSeen
import dev.ipf.whitenoise.android.audio.retryComposerAudio
import dev.ipf.whitenoise.android.audio.unseenRecoveriesOf
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.navigation.composerFabContent
import dev.ipf.whitenoise.android.ui.navigation.floatingDictationAnchor
import dev.ipf.whitenoise.android.ui.theme.amoledSurfaceBorderStroke
import kotlinx.coroutines.delay

internal const val DICTATION_KEPT_RECORDING_TAG = "dictation-kept-recording"

// The longest reason fits at doubled text size, and a short window still keeps its text field on screen.
private const val KEPT_RECORDING_TEXT_HEIGHT_DIVISOR = 3

// Longer than any page transition, and long enough to notice the card.
private const val RECOVERY_SEEN_MILLIS = 1_000L

// A screen reader says the name of the chat first and the card after it.
private const val RECOVERY_HEARD_MILLIS = 10_000L

// After a stall the frame that takes the composer away again can still be waiting.
private const val RECOVERY_SEEN_FRAMES = 2

/**
 * The composer's place for a dictation of this chat that was not transcribed: progress while it is retried, and
 * otherwise what went wrong with Retry and Discard. It is not modal, so typing, attachments and Send stay usable.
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
    RecoverySeenEffect(controller, ConversationDictationKey.from(accountRef, groupIdHex))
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
            ConversationDictationKeptRecordingNotice(
                access = access,
                retryEnabled = controller.canRetryComposerAudio(access),
                onRetry = { controller.retryComposerAudio(access) },
                onDiscard = { controller.discardComposerAudio(access) },
            )
        } else {
            ConversationDictationRecoveryStatus(access)
        }
    }
}

/**
 * Reports the waiting recordings of [chat] as seen once someone has had them in front of them for long enough. The time
 * starts when the recording and the chat are both there, and again after every absence. It takes a moment on purpose: a
 * page that covers the chat can leave the composer in the composition while it opens, and after a return the composer
 * is there for some frames before that page is. Whoever leaves earlier gets the notice, one too many at worst.
 */
@Composable
private fun RecoverySeenEffect(
    controller: ConversationDictationController,
    chat: ConversationDictationKey,
) {
    val waiting = controller.unseenRecoveriesOf(chat)
    val inFront = controller.landing?.chat == chat
    val context = LocalContext.current
    val accessibilityManager = LocalAccessibilityManager.current
    LaunchedEffect(controller, chat, waiting, inFront, accessibilityManager) {
        if (!inFront || waiting.isEmpty()) return@LaunchedEffect
        val spoken = context.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
        val least = if (spoken) RECOVERY_HEARD_MILLIS else RECOVERY_SEEN_MILLIS
        delay(accessibilityManager?.calculateRecommendedTimeoutMillis(least, containsText = true) ?: least)
        repeat(RECOVERY_SEEN_FRAMES) { withFrameNanos {} }
        controller.onRecoveriesSeen(chat, waiting)
    }
}

/** Says why a recording was not transcribed, in wrapping text, and offers the only two things to do with it. */
@Composable
internal fun ConversationDictationKeptRecordingNotice(
    access: ConversationDictationComposerAccess,
    retryEnabled: Boolean,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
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
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .testTag(DICTATION_KEPT_RECORDING_TAG),
    ) {
        Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 8.dp, bottom = 4.dp)) {
            Column(
                Modifier
                    .heightIn(max = textHeight)
                    .fadingVerticalScroll()
                    .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            ) {
                Text(
                    stringResource(R.string.dictation_recovery_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    dictationFailureLabel(access.failure ?: ConversationDictationFailure.Unknown),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            FlowRow(Modifier.align(Alignment.End)) {
                TextButton(onClick = onDiscard) { Text(stringResource(R.string.discard)) }
                TextButton(onClick = onRetry, enabled = retryEnabled) { Text(stringResource(R.string.retry)) }
            }
        }
    }
}
