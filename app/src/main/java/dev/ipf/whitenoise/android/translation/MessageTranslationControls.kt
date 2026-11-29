@file:Suppress("FunctionNaming") // Unit-returning Compose controls use the established PascalCase convention.

package dev.ipf.whitenoise.android.translation

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.AppMessageRecordFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.EditState
import dev.ipf.whitenoise.android.core.MessageProjector
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import dev.ipf.whitenoise.android.ui.theme.InteractionStateOpacity
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance

/**
 * The message's translation identity for its current text and target, or null when it cannot be translated.
 * An unusable saved target leaves the target empty, so automatic translation waits for an explicit choice instead
 * of substituting one, while the menu's Translate falls back to the device language for that message.
 */
@Composable
internal fun rememberMessageTranslationSource(
    messageId: String,
    text: String,
    account: String?,
    group: String,
    automaticEligible: Boolean,
    selectedTarget: String? = null,
    sourceRevision: String = "",
    incomingRecordedAt: ULong? = null,
): TranslationSource? {
    val session = LocalConversationTranslation.current
    val preferences = LocalTranslationPreferences.current
    val revision = preferences?.changes?.collectAsState()?.value
    val choice = account?.let { preferences?.effective(it, group) }
    val target = selectedTarget ?: choice?.target
    val source =
        remember(messageId, text, target, sourceRevision, account, group, choice != null, incomingRecordedAt) {
            choice
                ?.takeIf { text.isNotBlank() && text.length <= MAX_TRANSLATION_TEXT }
                ?.let { TranslationSource(messageId, text, target.orEmpty(), sourceRevision, incomingRecordedAt) }
        }
    // Session epoch, failure and capacity are watched inside the effect rather than keyed in composition: every
    // bubble reads this, and one source's removal would otherwise recompose every visible message.
    LaunchedEffect(source, session, revision, automaticEligible) {
        session?.replyLanguage?.sourceChanged(messageId, source)
        val enabled = automaticEligible && choice?.enabled == true
        if (source == null || session == null || !enabled) return@LaunchedEffect
        if (!OfflineTranslatorLanguageCatalog.supportsTarget(source.target)) return@LaunchedEffect
        snapshotFlow { Triple(session.epoch, session.failure, session.capacityRevision) }.collect {
            session.request(source, automatic = true)
        }
    }
    DisposableEffect(source, session) { onDispose { source?.let { session?.remove(it) } } }
    return source
}

/** A message body's translation identity: the native record epoch and its latest accepted edit. */
internal fun translationSourceRevision(
    record: AppMessageRecordFfi,
    edit: EditState?,
): String = listOf(record.sourceEpoch, edit?.count, edit?.versions?.lastOrNull()?.messageIdHex).joinToString(":")

/** The conversation's view of a message: its current revision, removal, or nothing once outside the loaded window. */
internal sealed interface ObservedMessage {
    data class Present(
        val revision: String,
    ) : ObservedMessage

    data object Removed : ObservedMessage
}

internal fun ConversationController.observedMessage(messageId: String): ObservedMessage? {
    if (messageId in pendingTimelineRemovedMessageIds || MessageProjector.isDeleted(messageId, deletedMessageIds)) {
        return ObservedMessage.Removed
    }
    val item = timeline.firstOrNull { it.record.messageIdHex == messageId } ?: return null
    return if (item.projected?.deleted == true) {
        ObservedMessage.Removed
    } else {
        ObservedMessage.Present(translationSourceRevision(item.record, editsByTarget[messageId]))
    }
}

/**
 * Retires a selected reply's retained language when the conversation sees that message edited or deleted, including
 * while its bubble is not composed. Scrolling and window changes leave the evidence alone.
 */
internal fun ReplyLanguageEvidence.observe(
    messageId: String,
    observed: ObservedMessage?,
) {
    when (observed) {
        is ObservedMessage.Present -> revisionObserved(messageId, observed.revision)
        ObservedMessage.Removed -> revisionObserved(messageId, null)
        null -> Unit
    }
}

/**
 * Follows the selected reply's observed revision for as long as the conversation route runs it. It selects the same
 * reply as the composer does, so an observation that lands before the composer's selection is not dropped.
 */
internal suspend fun ConversationTranslationSession.observeReplyLanguage(controller: ConversationController) {
    snapshotFlow { controller.replyingTo?.messageIdHex?.let { it to controller.observedMessage(it) } }
        .distinctUntilChanged()
        .collect { observation ->
            observation?.let { (id, seen) ->
                replyLanguage.select(id)
                replyLanguage.observe(id, seen)
            }
        }
}

@Composable
internal fun ReplyLanguageObservationEffect(
    session: ConversationTranslationSession,
    controller: ConversationController,
) {
    LaunchedEffect(session, controller) { session.observeReplyLanguage(controller) }
}

/** Width of the toggle slot in the bubble's otherwise empty gutter; the slot is only as tall as the disc. */
internal val MessageTranslationToggleSlotWidth = 48.dp

/** Vertical gap between stacked side discs, such as transcribe above translate. */
internal val MessageSideDiscSpacing = 4.dp
private val MessageSideDiscSize = 28.dp
private val MessageSideDiscIconSize = 18.dp
private val MessageSidePendingRingSize = 18.dp
private val MessageSidePendingRingStroke = 2.dp

/**
 * The side control for a translated message: a progress ring while work is pending, otherwise a translate disc
 * that switches between the translation and the original. It fills the slot its parent measures for it and
 * emits nothing when the message has neither pending work nor a result.
 */
@Composable
internal fun MessageTranslationToggle(
    source: TranslationSource?,
    modifier: Modifier = Modifier,
) {
    val session = LocalConversationTranslation.current
    if (session == null || source == null) return
    val rendition = session.renditions[source]
    if (session.isPending(source)) {
        MessageSidePendingRing(
            description = stringResource(R.string.translation_loading),
            modifier = modifier.testTag(MESSAGE_TRANSLATION_PENDING_TEST_TAG),
        )
    } else if (rendition != null) {
        MessageSideDisc(
            on = rendition.showTranslation,
            description = stringResource(R.string.translation_title),
            onToggle = { session.toggle(source) },
            modifier = modifier.testTag(MESSAGE_TRANSLATION_TOGGLE_TEST_TAG),
        ) {
            MessageSideDiscIcon(R.drawable.ic_translate)
        }
    }
}

/**
 * One gutter switch shared by translation and transcription: a filled disc when on, an outlined disc when off.
 * The gutter receives taps, while feedback draws inside the centered circular surface.
 * [stateDescription] lets a disc announce in-flight work while staying tappable to cancel it.
 */
@Composable
internal fun MessageSideDisc(
    on: Boolean,
    description: String,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    stateDescription: String? = null,
    discSize: Dp = MessageSideDiscSize,
    content: @Composable () -> Unit,
) {
    val outline = amoledOutlineBorder()
    val colors = MaterialTheme.colorScheme
    val contentColor = if (on) colors.onPrimary else colors.onSurfaceVariant
    val interactions = remember { MutableInteractionSource() }
    val pressAlpha by rememberMessageSideDiscPressAlpha(interactions)
    val focused by interactions.collectIsFocusedAsState()
    val hovered by interactions.collectIsHoveredAsState()
    Box(
        modifier =
            modifier
                .toggleable(
                    value = on,
                    interactionSource = interactions,
                    indication = null,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = onToggle,
                ).semantics {
                    contentDescription = description
                    stateDescription?.let { this.stateDescription = it }
                },
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.size(discSize),
            shape = CircleShape,
            color =
                when {
                    on -> colors.primary
                    outline != null -> colors.surface
                    else -> Color.Transparent
                },
            contentColor = if (enabled) contentColor else contentColor.copy(alpha = DISABLED_ALPHA),
            border = if (on) null else outline ?: BorderStroke(1.dp, colors.outline),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .drawBehind {
                        val stateAlpha =
                            when {
                                focused -> InteractionStateOpacity.PRESSED_OR_FOCUSED
                                hovered -> InteractionStateOpacity.HOVERED
                                else -> 0f
                            }
                        val alpha = maxOf(pressAlpha, stateAlpha)
                        if (alpha > 0f) drawCircle(contentColor.copy(alpha = alpha))
                    },
                contentAlignment = Alignment.Center,
            ) {
                content()
            }
        }
    }
}

/** Keeps quick taps visible when the scrollable timeline emits press and release in the same frame. */
@Composable
private fun rememberMessageSideDiscPressAlpha(interactions: MutableInteractionSource): State<Float> {
    val pressAlpha = remember(interactions) { Animatable(0f) }
    LaunchedEffect(interactions) {
        interactions.interactions
            .filterIsInstance<PressInteraction>()
            .collectLatest { interaction ->
                when (interaction) {
                    is PressInteraction.Press -> pressAlpha.snapTo(InteractionStateOpacity.PRESSED_OR_FOCUSED)
                    is PressInteraction.Release -> {
                        pressAlpha.snapTo(InteractionStateOpacity.PRESSED_OR_FOCUSED)
                        pressAlpha.animateTo(0f, tween(durationMillis = 150))
                    }
                    is PressInteraction.Cancel -> pressAlpha.snapTo(0f)
                    else -> Unit
                }
            }
    }
    return pressAlpha.asState()
}

@Composable
internal fun MessageSideDiscIcon(icon: Int) {
    Icon(painter = painterResource(icon), contentDescription = null, modifier = Modifier.size(MessageSideDiscIconSize))
}

/** The in-disc spinner for work that the same disc can still cancel. */
@Composable
internal fun MessageSideDiscProgress() {
    CircularProgressIndicator(
        modifier = Modifier.size(MessageSidePendingRingSize),
        strokeWidth = MessageSidePendingRingStroke,
        color = LocalContentColor.current,
    )
}

@Composable
private fun MessageSidePendingRing(
    description: String,
    modifier: Modifier,
) {
    Box(
        modifier =
            modifier.semantics {
                contentDescription = description
                liveRegion = LiveRegionMode.Polite
            },
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(MessageSidePendingRingSize),
            strokeWidth = MessageSidePendingRingStroke,
        )
    }
}

private const val DISABLED_ALPHA = 0.38f

internal const val MESSAGE_TRANSLATION_TOGGLE_TEST_TAG = "message-translation-toggle"
internal const val MESSAGE_TRANSLATION_PENDING_TEST_TAG = "message-translation-pending"

/**
 * The message menu's Translate action, which asks nothing: the engine detects the source language and translates
 * into the chat's target, or into the device language when no usable target is saved. A translation already made
 * for this message is shown again rather than requested twice. Returns the source the result is keyed under;
 * failures surface as the conversation notice.
 */
internal fun ConversationTranslationSession.translateMessage(source: TranslationSource): TranslationSource {
    val target = source.target.takeIf(OfflineTranslatorLanguageCatalog::supportsTarget)
    val request = source.copy(target = target ?: OfflineTranslatorLanguageCatalog.systemTarget())
    val rendition = renditions[request]
    if (rendition == null) {
        retry()
        request(request)
    } else if (!rendition.showTranslation) {
        toggle(request)
    }
    return request
}

/**
 * The one-time notice before the menu's first Translate sends text to the engine, shared with the composer: once
 * accepted on this install, Translate never asks again.
 */
@Composable
internal fun MessageTranslationNotice(
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
) {
    ConfirmDialog(
        title = stringResource(R.string.translation_title),
        message = stringResource(R.string.translation_privacy_warning),
        confirmLabel = stringResource(R.string.accept),
        onConfirm = onAccept,
        onDismiss = onDismiss,
    )
}

/** Sanitized, localized recovery copy for a failure; engine messages and languages are never shown. */
internal fun translationFailureResource(failure: TranslationFailure): Int {
    val unverified = R.string.translation_unverified_engine
    return when (failure) {
        TranslationFailure.MISSING_ENGINE -> R.string.translation_missing_engine
        TranslationFailure.UNVERIFIED_ENGINE, TranslationFailure.INCOMPATIBLE_ENGINE -> unverified
        TranslationFailure.DETECTION -> R.string.translation_detection_failed
        TranslationFailure.SOURCE_MODEL -> R.string.translation_source_model_missing
        TranslationFailure.ENGINE_UPDATE_REQUIRED -> R.string.translation_engine_update_required
        else -> R.string.translation_engine_failed
    }
}

/**
 * The conversation notice for a failed translation. A missing engine, a missing source pack and an engine too old
 * for the language each name their own fix; anything else points to retrying or the engine in settings.
 */
internal fun recoveryNotice(failure: TranslationFailure?): Int =
    when (failure) {
        TranslationFailure.ENGINE_UPDATE_REQUIRED -> R.string.translation_engine_update_required
        TranslationFailure.MISSING_ENGINE -> R.string.translation_missing_engine
        TranslationFailure.SOURCE_MODEL -> R.string.translation_source_model_missing
        else -> R.string.translation_recovery_notice
    }
