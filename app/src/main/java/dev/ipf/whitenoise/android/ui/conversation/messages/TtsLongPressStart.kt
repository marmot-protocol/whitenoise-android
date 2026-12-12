package dev.ipf.whitenoise.android.ui.conversation.messages

import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.audio.tts.resolveTtsSpeakableSource
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.captureTtsAccountOwner
import dev.ipf.whitenoise.android.ui.conversation.currentSpeakableEditText

/** Frozen UI intent; it contains no independently persisted message or sentence state. */
internal data class TtsLongPressStart(
    val renderedHit: RenderedTextHit?,
    val sourceText: String?,
    val accountRef: String?,
    val groupIdHex: String,
    val runtimeGeneration: Int,
    val allowStandaloneFallback: Boolean = false,
) {
    fun isCurrent(
        text: String?,
        account: String?,
        group: String,
        generation: Int,
    ): Boolean {
        val sameOwner = accountRef == account && groupIdHex == group && runtimeGeneration == generation
        return sameOwner && sourceText == text
    }
}

internal fun captureTtsLongPressStart(
    hit: RenderedTextHit?,
    sourceText: String?,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): TtsLongPressStart =
    TtsLongPressStart(
        hit,
        sourceText,
        controller.boundAccountRef,
        controller.group.groupIdHex,
        appState.runtimeGeneration,
        allowStandaloneFallback = controller.timeline.isEmpty(),
    )

/** Retires a captured speech start when the pressed message or its owner changes. */
internal fun captureTtsLongPressGuard(
    owner: TtsLongPressStart,
    record: AppMessageRecordFfi,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): () -> Boolean {
    val accountIsCurrent = appState.captureTtsAccountOwner(owner.accountRef)
    return {
        accountIsCurrent() &&
            controller.acceptsConversationActionOwner(owner.accountRef, owner.groupIdHex) &&
            isTtsLongPressStartCurrent(owner, record, controller, appState)
    }
}

/** Re-read the existing timeline/edit projection without introducing another source store. */
internal fun isTtsLongPressStartCurrent(
    owner: TtsLongPressStart,
    record: AppMessageRecordFfi,
    controller: ConversationController,
    appState: WhiteNoiseAppState,
): Boolean {
    val visible = controller.timeline.firstOrNull { it.record.messageIdHex == record.messageIdHex }
    val live = if (visible != null) controller.currentActionTimelineItem(record.messageIdHex) else null
    val effectiveRecord =
        live?.record ?: record.takeIf { owner.allowStandaloneFallback && controller.timeline.isEmpty() }
    val source =
        effectiveRecord?.let {
            resolveTtsSpeakableSource(it, controller.currentSpeakableEditText(record.messageIdHex, live))
        }
    val revoked =
        effectiveRecord == null ||
            effectiveRecord.invalidated ||
            record.messageIdHex in controller.deletedMessageIds
    val projectedRevoked = live?.projected?.deleted == true || live?.projected?.invalidationStatus != null
    return !revoked &&
        !projectedRevoked &&
        owner.isCurrent(
            source?.text,
            appState.activeAccountRef,
            controller.group.groupIdHex,
            appState.runtimeGeneration,
        )
}
