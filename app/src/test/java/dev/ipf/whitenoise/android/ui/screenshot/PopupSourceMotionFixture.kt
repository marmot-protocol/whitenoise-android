package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.PopupSourceActivation
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDialogChoiceRow
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsRowContext

internal const val POPUP_SOURCE_ROW_TAG = "popup_source_row"

/** A settings link that hands its bounds to the dialog it opens, so the dialog grows out of the row and back. */
@Suppress("FunctionNaming")
@Composable
internal fun PopupSourceRow(
    context: SettingsRowContext,
    sourceOwner: Any,
    sourceActivation: PopupSourceActivation?,
    onSourceActivated: (PopupSourceActivation?) -> Unit,
    onClick: () -> Unit,
) {
    val view = LocalView.current
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    var coordinates by remember(sourceOwner) { mutableStateOf<LayoutCoordinates?>(null) }
    val sourceOwnsContour = { sourceActivation?.ownerKey == sourceOwner && sourceActivation?.ownsContour == true }
    val border = if (context.borderColor.isSpecified) BorderStroke(1.dp, context.borderColor) else null
    SettingsLink(
        context =
            SettingsRowContext(
                context.shapes,
                context.containerColor,
                context.borderColor,
                suppressChrome = { context.suppressChrome() || sourceOwnsContour() },
                suppressSeam = { context.suppressSeam() || sourceOwnsContour() },
            ),
        title = "Read aloud",
        onClick = {
            val shape = context.shapes.shape
            onSourceActivated(
                PopupSourceActivation.capture(
                    sourceOwner,
                    coordinates,
                    view,
                    shape,
                    context.containerColor,
                    border,
                    density,
                    direction,
                ),
            )
            onClick()
        },
        modifier = Modifier.onGloballyPositioned { coordinates = it }.testTag(POPUP_SOURCE_ROW_TAG),
        value = "Use global default",
        leading = { SettingsLeadingIcon(R.drawable.ic_record_voice_over) },
    )
}

/** Three plain choices for the dialog body. */
@Suppress("FunctionNaming")
@Composable
internal fun PopupSourceChoices(
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    Column(Modifier.selectableGroup()) {
        listOf("Use default (Off)", "On", "Off").forEachIndexed { index, title ->
            WhiteNoiseDialogChoiceRow(title = title, enabled = enabled, selected = index == 0, onClick = onSelect)
        }
    }
}
