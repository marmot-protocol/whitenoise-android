package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.rememberSheetTerminalMotion
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseElevation

private const val PROGRESS_ANIMATION_MILLIS = 200

/** Copy and progress displayed without taking focus away from the screen below. */
internal data class BackgroundOperationSummary(
    val title: String,
    val testTag: String,
    val progress: Float? = null,
    val detail: String? = null,
    val count: String? = null,
    val maxTitleLines: Int = 1,
    val maxDetailLines: Int = 1,
)

/** Actions available in the operation's current phase. */
internal class BackgroundOperationActions(
    val cancel: (() -> Unit)?,
    val retry: (() -> Unit)?,
    val dismiss: (() -> Unit)?,
)

/** The shared compact status strip with its optional, operation-specific details. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun BackgroundOperationStatus(
    summary: BackgroundOperationSummary,
    actions: BackgroundOperationActions,
    modifier: Modifier = Modifier,
    padStatusBars: Boolean = true,
    icon: @Composable () -> Unit,
    details: @Composable () -> Unit,
) {
    var detailsVisible by rememberSaveable { mutableStateOf(false) }
    val animatedProgress =
        animateFloatAsState(
            targetValue = summary.progress ?: 1f,
            animationSpec = tween(durationMillis = PROGRESS_ANIMATION_MILLIS),
            label = "backgroundOperationProgress",
        )
    val surfaceModifier =
        modifier
            .fillMaxWidth()
            .then(if (padStatusBars) Modifier.statusBarsPadding() else Modifier)
            .semantics { liveRegion = LiveRegionMode.Polite }
    Surface(tonalElevation = WhiteNoiseElevation.Docked, modifier = surfaceModifier) {
        Column(modifier = Modifier.fillMaxWidth()) {
            BackgroundOperationStatusRow(summary, actions, onDetails = { detailsVisible = true }, icon = icon)
            if (summary.progress != null) {
                LinearProgressIndicator(
                    progress = { animatedProgress.value },
                    modifier = Modifier.fillMaxWidth().clearAndSetSemantics {},
                )
            }
        }
    }
    if (detailsVisible) {
        BackgroundOperationDetailsSheet(actions, onClose = { detailsVisible = false }, details = details)
    }
}

/** The details entry point with the currently available terminal actions. */
@Composable
@Suppress("FunctionNaming")
private fun BackgroundOperationStatusRow(
    summary: BackgroundOperationSummary,
    actions: BackgroundOperationActions,
    onDetails: () -> Unit,
    icon: @Composable () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier =
                Modifier
                    .weight(1f)
                    .heightIn(min = 48.dp)
                    .testTag(summary.testTag)
                    .clickable(
                        role = Role.Button,
                        onClickLabel = stringResource(R.string.details),
                        onClick = onDetails,
                    ).padding(start = Dimens.spaceLg, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            icon()
            Column(modifier = Modifier.weight(1f)) {
                EmojiLabel(
                    text = summary.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = summary.maxTitleLines,
                    overflow = TextOverflow.Ellipsis,
                )
                if (summary.detail != null) {
                    EmojiLabel(
                        text = summary.detail,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = summary.maxDetailLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (summary.count != null) {
                Text(
                    text = summary.count,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (summary.progress != null) {
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        actions.retry?.let { retry -> TextButton(onClick = retry) { Text(stringResource(R.string.retry)) } }
        actions.dismiss?.let { dismiss ->
            IconButton(onClick = dismiss) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.dismiss))
            }
        }
    }
}

/** Gives every background operation the same dismiss motion and action placement. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("FunctionNaming")
private fun BackgroundOperationDetailsSheet(
    actions: BackgroundOperationActions,
    onClose: () -> Unit,
    details: @Composable () -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val terminal = rememberSheetTerminalMotion(sheet)
    WhiteNoiseModalBottomSheet(onDismissRequest = { terminal.close(onClose) }, sheetState = sheet) {
        details()
        FlowRow(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Dimens.spaceLg, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            TextButton(onClick = { terminal.close(onClose) }) { Text(stringResource(R.string.close)) }
            actions.cancel?.let { cancel -> TextButton(onClick = cancel) { Text(stringResource(R.string.cancel)) } }
            actions.retry?.let { retry -> TextButton(onClick = retry) { Text(stringResource(R.string.retry)) } }
            actions.dismiss?.let { dismiss ->
                TextButton(
                    onClick = {
                        terminal.close {
                            onClose()
                            dismiss()
                        }
                    },
                ) { Text(stringResource(R.string.dismiss)) }
            }
        }
    }
}
