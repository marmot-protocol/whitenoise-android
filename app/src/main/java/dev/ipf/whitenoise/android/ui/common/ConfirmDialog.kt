package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion

/**
 * A yes/no confirmation on the app dialog; a destructive confirm takes the error role, and [dismissLabel] replaces
 * Cancel. [identity] is the body-content slot shown below [message] (the acting identity, an identifier, or the whole
 * body when [message] is null). The title and message draw custom emoji artwork, since they often quote a folder,
 * chat or person name. The tags, [confirmModifier] and [closeOnConfirm] exist for the few flows that keep the dialog
 * open while they run. [scrollTitleWithBody] lets a long title scroll so the actions stay reachable in short windows.
 * [compactNotice] supplies the short-window content that must precede the scrollable confirmation. Cancel stays
 * available below it.
 */
@Suppress("FunctionNaming", "LongParameterList", "LongMethod")
@Composable
internal fun ConfirmDialog(
    title: String,
    message: String?,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = false,
    dismissLabel: String? = null,
    identity: (@Composable () -> Unit)? = null,
    confirmEnabled: Boolean = true,
    ownerKey: Any? = dev.ipf.whitenoise.android.ui.settings.LocalSettingsCardMorph.current,
    modifier: Modifier = Modifier,
    icon: (@Composable () -> Unit)? = null,
    closeOnConfirm: Boolean = true,
    confirmModifier: Modifier = Modifier,
    confirmTag: String = "confirmation.confirm",
    cancelTag: String = "confirmation.cancel",
    emojiLabels: Boolean = true,
    protectInput: Boolean = false,
    onDismissStart: () -> Unit = {},
    scrollTitleWithBody: Boolean = false,
    compactNotice: (@Composable () -> Unit)? = null,
) {
    val fixedTitle: (@Composable () -> Unit)? =
        if (scrollTitleWithBody) {
            null
        } else {
            {
                if (protectInput) {
                    ProtectDialogInput { snackbar ->
                        Column {
                            ConfirmText(title, emojiLabels)
                            WhiteNoiseSnackbarHost(snackbar)
                        }
                    }
                } else {
                    ConfirmText(title, emojiLabels)
                }
            }
        }
    val confirmAction: @Composable PopupSurfaceMotion.() -> Unit = {
        TextButton(
            onClick = { if (closeOnConfirm) closeNow(onConfirm) else onConfirm() },
            enabled = confirmEnabled,
            modifier = confirmModifier.testTag(confirmTag),
            colors =
                if (destructive) {
                    ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.textButtonColors()
                },
        ) { Text(confirmLabel) }
    }
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        onDismissStart = onDismissStart,
        ownerKey = ownerKey,
        modifier = modifier,
        icon = icon,
        confirmButton = { if (compactNotice == null) confirmAction() },
        dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag(cancelTag)) {
                Text(dismissLabel ?: stringResource(R.string.cancel))
            }
        },
        title = fixedTitle,
        text = {
            val scrollingTitle = title.takeIf { scrollTitleWithBody }
            val compactConfirm: (@Composable () -> Unit)? =
                if (compactNotice != null) {
                    { confirmAction() }
                } else {
                    null
                }
            if (scrollTitleWithBody && protectInput) {
                ProtectDialogInput { snackbar ->
                    Column {
                        WhiteNoiseSnackbarHost(snackbar)
                        ConfirmationBody(
                            title = scrollingTitle,
                            message = message,
                            identity = identity,
                            emojiLabels = emojiLabels,
                            compactNotice = compactNotice,
                            compactConfirm = compactConfirm,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
            } else {
                ConfirmationBody(scrollingTitle, message, identity, emojiLabels, compactNotice, compactConfirm)
            }
        },
    )
}

/** Keep the compact notice and its confirmation in the same scroll order, with the identity below them. */
@Suppress("FunctionNaming")
@Composable
private fun ConfirmationBody(
    title: String?,
    message: String?,
    identity: (@Composable () -> Unit)?,
    emojiLabels: Boolean,
    compactNotice: (@Composable () -> Unit)?,
    compactConfirm: (@Composable () -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fadingVerticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        val headingModifier = Modifier.semantics { heading() }
        if (compactNotice != null) {
            compactNotice()
        } else if (title != null) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                ProvideTextStyle(MaterialTheme.typography.headlineSmall) {
                    ConfirmText(title, emojiLabels, headingModifier)
                }
            }
        }
        message?.let { ConfirmText(it, emojiLabels) }
        compactConfirm?.invoke()
        identity?.invoke()
    }
}

/** Preserve the caller's choice of plain text for fixed notices and authored emoji elsewhere. */
@Suppress("FunctionNaming")
@Composable
private fun ConfirmText(
    text: String,
    emoji: Boolean,
    modifier: Modifier = Modifier,
) {
    if (emoji) EmojiLabel(text, modifier) else Text(text, modifier)
}

/**
 * Extends a dialog row by [overhang] past both horizontal edges of its parent without subcomposition,
 * keeping the centered overhang geometry of `requiredWidth(maxWidth + overhang * 2)`.
 */
internal fun Modifier.dialogRowOverhang(overhang: Dp = ChoiceDialogDefaults.RowOverhang): Modifier =
    layout { measurable, constraints ->
        val overhangPx = overhang.roundToPx()
        val parentWidth = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
        val childConstraints =
            if (constraints.hasBoundedWidth) {
                val expandedWidth = parentWidth + overhangPx * 2
                constraints.copy(minWidth = expandedWidth, maxWidth = expandedWidth)
            } else {
                constraints
            }
        val placeable = measurable.measure(childConstraints)
        val reportedWidth = constraints.constrainWidth(parentWidth)
        val xOffset = (reportedWidth - placeable.width) / 2
        layout(reportedWidth, placeable.height) { placeable.placeRelative(xOffset, 0) }
    }
