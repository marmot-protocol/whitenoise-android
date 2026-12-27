package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateMap
import dev.ipf.whitenoise.android.core.ForwardMessagePayload
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ForwardOffWindowSourceOutcome
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitCapturedTextSources
import dev.ipf.whitenoise.android.state.isCapturedTextSourceGoneLive
import dev.ipf.whitenoise.android.ui.conversation.messages.LocalForwardNativeFreshnessIntervalMs
import dev.ipf.whitenoise.android.ui.conversation.messages.combineRestoredSubmitChecks
import dev.ipf.whitenoise.android.ui.conversation.messages.payloadsNeedNativeSubmitVerification
import java.util.UUID

/**
 * The open batch's captured payloads without any text whose source live state shows gone (#6383), or null when
 * nothing is left. A text dropped here also leaves the snapshot, so the picker offers only the rest. A text from an
 * edited source or a failed send stays, with the text it captured.
 */
@Composable
internal fun rememberBatchForwardPayloads(
    actionStates: ConversationBatchActionStates,
    controller: ConversationController,
): List<ForwardMessagePayload>? {
    val captured = actionStates.forwardSnapshot.value
    val kept =
        captured
            ?.filterNot { it is ForwardMessagePayload.Text && controller.isCapturedTextSourceGoneLive(it) }
            ?.takeIf { it.isNotEmpty() }
    LaunchedEffect(captured, kept) {
        if (kept != captured && actionStates.forwardSnapshot.value == captured) {
            actionStates.forwardSnapshot.value = kept
        }
    }
    return kept
}

/**
 * Keeps one stable request id for an open batch picker across payload reductions so persistence replaces the same
 * entry and Send or Close always clears it (#6383).
 */
@Composable
internal fun rememberBatchForwardRequestId(
    controller: ConversationController,
    actionStates: ConversationBatchActionStates,
): String =
    remember(controller.boundAccountRef, controller.group.groupIdHex) {
        actionStates.forwardRequestId.value ?: UUID.randomUUID().toString()
    }

/**
 * Confirm's checks for an open batch: native media verification when its media needs it, then the captured-text gate
 * (#6383), which asks MDK about every text source. Null when the batch needs neither.
 */
@Composable
@Suppress("LongParameterList")
internal fun rememberBatchForwardVerifySubmit(
    payloads: List<ForwardMessagePayload>,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
    selectedMessages: SnapshotStateMap<String, BatchMessageSelection>,
    actionStates: ConversationBatchActionStates,
): (suspend () -> Boolean)? {
    val freshnessMs = LocalForwardNativeFreshnessIntervalMs.current
    val hasMedia = payloads.any { it is ForwardMessagePayload.Media }
    val media: (suspend () -> Boolean)? =
        if (hasMedia || payloadsNeedNativeSubmitVerification(payloads, controller)) {
            { verifyBatchForwardForSubmit(payloads, controller, appState, selectedMessages, actionStates) }
        } else {
            null
        }
    val text: (suspend () -> Boolean)? =
        if (payloads.any { it is ForwardMessagePayload.Text }) {
            { verifyBatchTextSources(payloads, controller, actionStates, freshnessMs) }
        } else {
            null
        }
    return combineRestoredSubmitChecks(media, text)
}

/**
 * The captured-text gate for an open batch (#6383): asks MDK about every text source at Confirm, loaded or not, with
 * failed lookups retried while this Confirm owns the picker. A text found gone is dropped from the batch, so the
 * picker offers the rest, and this Confirm sends nothing. A pending send's text is judged by live state alone, since
 * MDK does not hold its temporary id yet. Returns true only when every text source still holds.
 */
internal suspend fun verifyBatchTextSources(
    payloads: List<ForwardMessagePayload>,
    controller: ConversationController,
    actionStates: ConversationBatchActionStates,
    freshnessMs: Long,
): Boolean {
    val account = controller.boundAccountRef ?: return false
    val texts = payloads.filterIsInstance<ForwardMessagePayload.Text>()
    val generation = controller.appState.runtimeGeneration
    val checks = controller.awaitCapturedTextSources(texts, account, generation, true, freshnessMs) ?: return false
    val gone = checks.filterValues { it.outcome == ForwardOffWindowSourceOutcome.Invalid }.keys
    if (gone.isNotEmpty() && actionStates.forwardSnapshot.value == payloads) {
        val kept = payloads.filterNot { it is ForwardMessagePayload.Text && it.sourceMessageIdHex in gone }
        actionStates.forwardSnapshot.value = kept.ifEmpty { null }
    }
    return checks.values.all { it.outcome == ForwardOffWindowSourceOutcome.Valid }
}
