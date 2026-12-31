@file:Suppress("FunctionNaming") // Jetpack Compose functions intentionally use PascalCase.

package dev.ipf.whitenoise.android.ui.devices

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ipf.marmotkit.DeviceLinkEmojiFfi
import dev.ipf.marmotkit.DeviceLinkEndReasonFfi
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.DeviceLinkCommand
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBarNavigation
import dev.ipf.whitenoise.android.ui.common.boundedIntrinsicHeight
import dev.ipf.whitenoise.android.ui.settings.SettingsCallout
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val DEVICE_LINK_CODE_TAG = "device_link.code"
internal const val DEVICE_LINK_STEP_TAG = "device_link.step"

/** The code's emoji per row: four over three, as the other apps draw it. */
private const val DEVICE_LINK_CODE_COLUMNS = 4

/** The most of a cell's width an emoji takes, so a large font shrinks it instead of cutting it off. */
private const val EMOJI_SHARE = 0.6f

/** An emoji's line height relative to its size. */
private const val EMOJI_LINE = 1.2f

/** The space on each side of an emoji's cell. */
private val NAME_PADDING = 4.dp

/** The commands that end a link, so the main action shows no progress for them. */
private val REFUSING_COMMANDS =
    setOf(DeviceLinkCommand.ReportMismatch, DeviceLinkCommand.Cancel, DeviceLinkCommand.Decline)

/** The share of a cell a shrunk word may fill, leaving room for rounding so it never wraps or ellipsizes. */
private const val NAME_FIT = 0.92f

/** An emoji's name as drawn: on one line, or one word per line when the whole name does not fit. */
private data class FittedName(
    val text: String,
    val lines: Int,
    val style: TextStyle,
)

/**
 * The code's [descriptions] in one shared label style, shrunk only as far as the widest single word needs to fit
 * [available], as the other apps scale their labels down. A name stays on one line when it fits at that size, and
 * otherwise takes a line per word, so a word never breaks, nothing is cut off and every name reads the same size.
 */
@Composable
private fun rememberFittedNames(
    descriptions: List<String>,
    available: Dp,
): List<FittedName> {
    val base = MaterialTheme.typography.labelMedium.copy(letterSpacing = 0.sp)
    val measurer = rememberTextMeasurer()
    val availablePx = with(LocalDensity.current) { available.toPx() }
    return remember(descriptions, base, availablePx, measurer) {
        fun width(text: String) = measurer.measure(text, base, softWrap = false, maxLines = 1).size.width
        val room = availablePx * NAME_FIT
        val words = descriptions.map { name -> name.split(' ').filter(String::isNotEmpty).ifEmpty { listOf(name) } }
        val widestWord = words.flatten().maxOfOrNull(::width) ?: 0
        val scale = if (widestWord > room) room / widestWord else 1f
        val style = base.copy(fontSize = base.fontSize * scale, lineHeight = base.lineHeight * scale)
        descriptions.zip(words) { name, parts ->
            val oneLine = parts.size == 1 || width(name) * scale <= room
            if (oneLine) FittedName(name, 1, style) else FittedName(parts.joinToString("\n"), parts.size, style)
        }
    }
}

internal const val DEVICE_LINK_PRIMARY_TAG = "device_link.primary"
internal const val DEVICE_LINK_MISMATCH_TAG = "device_link.mismatch"
internal const val DEVICE_LINK_SECONDARY_TAG = "device_link.secondary"
internal const val DEVICE_LINK_FAILED_TAG = "device_link.failed"

/** What the user can do on a link step. Each maps to one native call or to leaving the step. */
internal enum class DeviceLinkAction(
    @param:StringRes val label: Int,
) {
    ConfirmMatch(R.string.link_device_they_match),
    DontMatch(R.string.link_device_they_dont_match),
    Cancel(R.string.cancel),
    TryAgain(R.string.link_device_try_again),
    Retry(R.string.retry),
    Link(R.string.link_request_link),
    NotNow(R.string.link_request_not_now),
    Done(R.string.done),
    Close(R.string.close),
    DontLink(R.string.link_request_dont_link),
    ReviewDevices(R.string.link_request_review_devices),
}

/**
 * One step of linking as a screen shows it: what to say, the code to compare when MDK supplies one, and at most
 * one main action beside one way out. A step that asks the user to compare also offers the [mismatch] answer between
 * the two. Every field follows MDK's state; nothing here advances the link.
 */
internal data class DeviceLinkStep(
    @param:StringRes val title: Int,
    @param:StringRes val detail: Int,
    val detailArgs: List<String> = emptyList(),
    val code: List<DeviceLinkEmojiFfi> = emptyList(),
    val primary: DeviceLinkAction? = null,
    val mismatch: DeviceLinkAction? = null,
    val secondary: DeviceLinkAction? = null,
    val inProgress: Boolean = false,
)

/**
 * The step for MDK's new-device [state]. Waiting, comparing and joining are never shown as finished: only
 * [NewDeviceLinkStateFfi.Linked] says the device is linked, and an ended link names MDK's reason and offers an
 * explicit new attempt instead of resuming the old one.
 */
internal fun newDeviceLinkStep(state: NewDeviceLinkStateFfi): DeviceLinkStep =
    when (state) {
        NewDeviceLinkStateFfi.WaitingForAnswer ->
            DeviceLinkStep(
                title = R.string.link_device_waiting_title,
                detail = R.string.link_device_waiting_detail,
                secondary = DeviceLinkAction.Cancel,
                inProgress = true,
            )
        is NewDeviceLinkStateFfi.Comparing ->
            DeviceLinkStep(
                title = R.string.link_device_compare_title,
                detail = R.string.link_device_compare_detail,
                code = state.code,
                primary = DeviceLinkAction.ConfirmMatch,
                mismatch = DeviceLinkAction.DontMatch,
                secondary = DeviceLinkAction.Cancel,
            )
        NewDeviceLinkStateFfi.WaitingForOtherDevice ->
            DeviceLinkStep(
                title = R.string.link_device_waiting_other_title,
                detail = R.string.link_device_waiting_other_detail,
                secondary = DeviceLinkAction.Cancel,
                inProgress = true,
            )
        NewDeviceLinkStateFfi.Joining ->
            DeviceLinkStep(
                title = R.string.link_device_joining_title,
                detail = R.string.link_device_joining_detail,
                secondary = DeviceLinkAction.Cancel,
                inProgress = true,
            )
        NewDeviceLinkStateFfi.Linked ->
            DeviceLinkStep(
                title = R.string.link_device_linked_title,
                detail = R.string.link_device_linked_detail,
                primary = DeviceLinkAction.Done,
            )
        is NewDeviceLinkStateFfi.Ended ->
            DeviceLinkStep(
                title = R.string.link_device_this_title,
                detail = deviceLinkEndReason(state.reason),
                primary = DeviceLinkAction.TryAgain,
                secondary = DeviceLinkAction.Close,
            )
    }

/**
 * The step while MDK reports no link for this device. While a request is [starting] it reads as waiting; otherwise
 * nothing was sent, so it offers to try again and never a Cancel that has nothing to cancel.
 */
internal fun notStartedLinkStep(starting: Boolean): DeviceLinkStep =
    if (starting) {
        newDeviceLinkStep(NewDeviceLinkStateFfi.WaitingForAnswer).copy(secondary = DeviceLinkAction.Close)
    } else {
        DeviceLinkStep(
            title = R.string.link_device_this_title,
            detail = R.string.link_device_this_detail,
            primary = DeviceLinkAction.TryAgain,
            secondary = DeviceLinkAction.Close,
        )
    }

/**
 * True while this device's link waits for an answer, compares emoji or waits for the other device, the steps a lost
 * link strands. Joining is left out: MDK keeps its wait for the Welcome on disk, so a joining link can still finish
 * after MDK stops reporting it.
 */
internal fun NewDeviceLinkStateFfi.canBeLost(): Boolean = inProgress() && this !is NewDeviceLinkStateFfi.Joining

/**
 * The step after this device's link disappeared while it was still under way, as when MDK forgets it on a reconnect.
 * It says the link was interrupted and that the other device's old request must be closed before a new attempt.
 */
internal fun lostLinkStep(): DeviceLinkStep {
    val notStarted = notStartedLinkStep(starting = false)
    return notStarted.copy(detail = R.string.link_device_lost_detail)
}

/**
 * Explains why MDK ended a link. [DeviceLinkEndReasonFfi.CANNOT_LINK] covers capability checks and failures after
 * confirmation, so its message points to the other device for details.
 */
@StringRes
internal fun deviceLinkEndReason(reason: DeviceLinkEndReasonFfi): Int =
    when (reason) {
        DeviceLinkEndReasonFfi.CANCELLED -> R.string.link_device_ended_cancelled
        DeviceLinkEndReasonFfi.CANCELLED_ELSEWHERE -> R.string.link_device_ended_cancelled_elsewhere
        DeviceLinkEndReasonFfi.CODES_DIFFER -> R.string.link_device_ended_codes_differ
        DeviceLinkEndReasonFfi.VERIFICATION_FAILED -> R.string.link_device_ended_verification_failed
        DeviceLinkEndReasonFfi.TIMED_OUT -> R.string.link_device_ended_timed_out
        DeviceLinkEndReasonFfi.ANSWERED_ELSEWHERE -> R.string.link_device_ended_answered_elsewhere
        DeviceLinkEndReasonFfi.CANNOT_LINK -> R.string.link_device_ended_cannot_link
        DeviceLinkEndReasonFfi.UPDATE_OTHER_DEVICE -> R.string.link_device_ended_update_other
        DeviceLinkEndReasonFfi.REJECTED -> R.string.link_device_ended_rejected
        DeviceLinkEndReasonFfi.LINK_FAILED -> R.string.link_device_ended_link_failed
    }

/**
 * MDK's comparison code as large emoji in MDK's order, each above MDK's name for it, four over three and left to
 * right as the other apps draw it, so two screens can be compared line by line even when one of them uses a
 * right-to-left language. Each emoji is announced with its position and that name, so the order survives a screen
 * reader. The code itself is never logged or copied anywhere.
 */
@Composable
internal fun DeviceLinkCode(
    code: List<DeviceLinkEmojiFfi>,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxWidth().testTag(DEVICE_LINK_CODE_TAG)) {
        val spacing = WhiteNoiseSpacing.Related
        val cellWidth = (maxWidth - spacing * (DEVICE_LINK_CODE_COLUMNS - 1)) / DEVICE_LINK_CODE_COLUMNS
        val names = rememberFittedNames(code.map { it.description }, cellWidth - NAME_PADDING * 2)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(spacing)) {
                code.chunked(DEVICE_LINK_CODE_COLUMNS).forEachIndexed { row, emojis ->
                    Row(
                        Modifier.fillMaxWidth().boundedIntrinsicHeight(IntrinsicSize.Max),
                        Arrangement.spacedBy(spacing, Alignment.CenterHorizontally),
                    ) {
                        emojis.forEachIndexed { column, emoji ->
                            val index = row * DEVICE_LINK_CODE_COLUMNS + column
                            DeviceLinkEmojiCell(emoji, names[index], index + 1, code.size, cellWidth)
                        }
                    }
                }
            }
        }
    }
}

/**
 * One emoji of the code above its fitted [name] in a cell [width] wide, as tall as the tallest cell in its row. The
 * emoji shrinks only when the cell is too narrow.
 */
@Composable
private fun DeviceLinkEmojiCell(
    emoji: DeviceLinkEmojiFfi,
    name: FittedName,
    position: Int,
    count: Int,
    width: Dp,
) {
    val spoken = stringResource(R.string.link_device_emoji_position, position, count, emoji.description)
    val emojiStyle = MaterialTheme.typography.displaySmall
    val emojiSize = with(LocalDensity.current) { minOf(emojiStyle.fontSize.toDp(), width * EMOJI_SHARE).toSp() }
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.width(width).fillMaxHeight().clearAndSetSemantics { contentDescription = spoken },
    ) {
        Column(
            modifier = Modifier.padding(horizontal = NAME_PADDING, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(emoji.emoji, style = emojiStyle.copy(fontSize = emojiSize, lineHeight = emojiSize * EMOJI_LINE))
            Text(
                text = name.text,
                style = name.style,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                maxLines = name.lines,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * The shared layout of a link step: a heading, one explanation announced when it changes, the comparison code when
 * there is one, any extra [content], then the step's actions. While a command runs the main action shows progress
 * and a second tap submits nothing. [failureMessage] explains a refusal on the step itself.
 */
@Suppress("LongParameterList")
@Composable
internal fun DeviceLinkStepLayout(
    screenTitle: String,
    step: DeviceLinkStep,
    running: DeviceLinkCommand?,
    onBack: () -> Unit,
    onAction: (DeviceLinkAction) -> Unit,
    primaryEnabled: Boolean = true,
    failureMessage: Int? = null,
    onCodeVisible: (() -> Unit)? = null,
    closeNavigation: Boolean = false,
    content: (@Composable () -> Unit)? = null,
) {
    val nav = if (closeNavigation) WhiteNoiseTopBarNavigation.Close else WhiteNoiseTopBarNavigation.Back
    WhiteNoiseScaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        topBar = {
            WhiteNoiseTopBar(
                title = screenTitle,
                onBack = onBack,
                navigation = nav,
                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
            )
        },
    ) { padding ->
        SettingsList(
            modifier = Modifier.padding(padding).testTag(DEVICE_LINK_STEP_TAG),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
        ) {
            deviceLinkStepItems(step, running, primaryEnabled, failureMessage, onCodeVisible, onAction, content)
        }
    }
}

@Suppress("LongParameterList")
private fun androidx.compose.foundation.lazy.LazyListScope.deviceLinkStepItems(
    step: DeviceLinkStep,
    running: DeviceLinkCommand?,
    primaryEnabled: Boolean,
    failureMessage: Int?,
    onCodeVisible: (() -> Unit)?,
    onAction: (DeviceLinkAction) -> Unit,
    content: (@Composable () -> Unit)?,
) {
    val block = Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
    item(key = "title") {
        Text(
            stringResource(step.title),
            style = MaterialTheme.typography.headlineSmall,
            modifier = block.semantics { heading() },
        )
    }
    item(key = "detail") {
        Text(
            stringResource(step.detail, *step.detailArgs.toTypedArray()),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = block.semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    if (step.inProgress && failureMessage == null) {
        item(key = "progress") { LinearProgressIndicator(modifier = block.fillMaxWidth()) }
    }
    if (step.code.isNotEmpty()) {
        item(key = "code") {
            val reportVisibility =
                if (onCodeVisible == null) {
                    Modifier
                } else {
                    Modifier.onGloballyPositioned {
                        val bounds = it.boundsInWindow()
                        if (bounds.width > 0f && bounds.height > 0f) onCodeVisible()
                    }
                }
            DeviceLinkCode(step.code, block.then(reportVisibility))
        }
    }
    if (content != null) {
        item(key = "content") {
            Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField)) { content() }
        }
    }
    if (failureMessage != null) {
        val polite = LiveRegionMode.Polite
        item(key = "failed") {
            SettingsCallout(
                text = stringResource(failureMessage),
                isError = true,
                modifier = Modifier.testTag(DEVICE_LINK_FAILED_TAG).semantics { liveRegion = polite },
            )
        }
    }
    item(key = "actions") {
        Column(block, verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
            DeviceLinkStepActions(step, running, primaryEnabled, onAction)
        }
    }
}

/** The step's main action, the answer that the emoji differ, then its way out. All are disabled while a command runs. */
@Composable
private fun DeviceLinkStepActions(
    step: DeviceLinkStep,
    running: DeviceLinkCommand?,
    primaryEnabled: Boolean,
    onAction: (DeviceLinkAction) -> Unit,
) {
    step.primary?.let { action ->
        val enabled = running == null && primaryEnabled
        // A press that began while Link was disabled must never finish on its enabled button.
        key(action, action != DeviceLinkAction.Link || enabled) {
            WhiteNoiseButton(
                onClick = { onAction(action) },
                enabled = enabled,
                loading = running != null && running !in REFUSING_COMMANDS,
                loadingLabel = stringResource(action.label),
                modifier = Modifier.fillMaxWidth().testTag(DEVICE_LINK_PRIMARY_TAG),
            ) { Text(stringResource(action.label)) }
        }
    }
    val refusals = listOf(step.mismatch to DEVICE_LINK_MISMATCH_TAG, step.secondary to DEVICE_LINK_SECONDARY_TAG)
    refusals.forEach { (action, tag) ->
        if (action == null) return@forEach
        WhiteNoiseOutlinedButton(
            onClick = { onAction(action) },
            enabled = running == null,
            modifier = Modifier.fillMaxWidth().testTag(tag),
        ) { Text(stringResource(action.label)) }
    }
}
