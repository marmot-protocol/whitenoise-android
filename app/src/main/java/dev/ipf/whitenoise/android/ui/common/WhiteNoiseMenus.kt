package dev.ipf.whitenoise.android.ui.common

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.design.AnimatedDropdownMenu
import dev.ipf.whitenoise.android.ui.testing.exposePerformanceTestTags
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/**
 * App dropdown menu on the prototype's surface: low container, AMOLED outline, one row per item. Call beside its
 * trigger inside the anchor's Box, so a toolbar menu anchors to its button (docs/ui-patterns.md, toolbar menus).
 * An item with a non-null [WhiteNoiseMenuItem.selected] is a choice: it carries radio semantics and the chosen row
 * shows a trailing check, so a value menu such as playback speed always shows the current value. [header] sits above
 * the rows, and a caller that swaps the rows for an inline editor passes the editor there with no items.
 * [keyboardPreserving] keeps the composer's keyboard up while the menu is open, as the composer's own menus need.
 * Material 1.5.0-alpha25's grouped Expressive menu replaces the body later.
 */
@Composable
fun WhiteNoiseDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    items: List<WhiteNoiseMenuItem>,
    modifier: Modifier = Modifier,
    header: (@Composable () -> Unit)? = null,
    keyboardPreserving: Boolean = false,
    anchorSpacing: Dp = 0.dp,
    itemPadding: PaddingValues = MenuDefaults.DropdownMenuItemContentPadding,
) {
    val menuScrollState = rememberScrollState()
    AnimatedDropdownMenu(
        scrollState = menuScrollState,
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier.exposePerformanceTestTags(),
        contentModifier = Modifier.scrollEdgeFade(menuScrollState),
        shape = MaterialTheme.shapes.medium,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        border = amoledOutlineBorder(),
        keyboardPreserving = keyboardPreserving,
        anchorSpacing = anchorSpacing,
    ) { surface ->
        header?.invoke()
        items.forEachIndexed { index, item ->
            item.sectionLabel?.let {
                WhiteNoiseMenuSectionLabel(it, divided = index > 0 || header != null, itemPadding = itemPadding)
            }
            val contentColor =
                if (item.destructive) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            val runAction: () -> Unit = {
                if (surface.acceptsInput) {
                    if (item.closesMenu) {
                        // The menu stays composed through its exit, so the action starts on the tap.
                        surface.closeNow {
                            onDismissRequest()
                            item.onClick()
                        }
                    } else {
                        item.onClick()
                    }
                }
            }
            val (originModifier, activate) =
                if (item.onOrigin != null) {
                    rememberMeasuredControlClick { origin ->
                        if (surface.acceptsInput) {
                            item.onOrigin.invoke(origin)
                            runAction()
                        }
                    }
                } else {
                    Modifier to runAction
                }
            WhiteNoiseDropdownMenuRow(item, contentColor, activate, originModifier, itemPadding)
        }
    }
}

/** Starts a group of rows: a divider after earlier rows, then the group's name as a heading. */
@Composable
private fun WhiteNoiseMenuSectionLabel(
    label: String,
    divided: Boolean,
    itemPadding: PaddingValues,
) {
    if (divided) AppDivider(Modifier.padding(vertical = MenuSectionGap))
    Text(
        label,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier =
            Modifier
                .padding(itemPadding)
                .padding(vertical = MenuSectionGap)
                .semantics { heading() },
    )
}

/** One menu row: the label, an optional leading icon, and a trailing check on the chosen value of a choice menu. */
@Composable
private fun WhiteNoiseDropdownMenuRow(
    item: WhiteNoiseMenuItem,
    contentColor: Color,
    activate: () -> Unit,
    originModifier: Modifier,
    itemPadding: PaddingValues,
) {
    DropdownMenuItem(
        text = { if (item.emojiLabel) EmojiLabel(item.label) else Text(item.label) },
        onClick = activate,
        modifier = item.modifier.then(originModifier).then(choiceSemantics(item.selected)),
        leadingIcon =
            item.icon?.let { icon ->
                {
                    Icon(
                        painterResource(icon),
                        contentDescription = null,
                        modifier = Modifier.size(MenuIconSize),
                    )
                }
            },
        trailingIcon =
            if (item.selected == true) {
                {
                    // Material's item colours leave the trailing icon untinted, so the check takes the row's colour.
                    Icon(
                        painterResource(R.drawable.ic_check),
                        contentDescription = null,
                        modifier = Modifier.size(MenuIconSize),
                        tint = contentColor,
                    )
                }
            } else {
                null
            },
        enabled = item.enabled,
        contentPadding = itemPadding,
        // Material's default disabled colours do not show on a dark menu, so an unavailable row names its own.
        colors =
            MenuDefaults.itemColors(
                textColor = contentColor,
                leadingIconColor = contentColor,
                disabledTextColor = MaterialTheme.colorScheme.onSurfaceVariant,
                disabledLeadingIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
    )
}

/** A choice row reads as one radio option of the menu, so TalkBack announces which value is current. */
private fun choiceSemantics(selected: Boolean?): Modifier =
    if (selected == null) {
        Modifier
    } else {
        Modifier.semantics {
            this.selected = selected
            role = Role.RadioButton
        }
    }

/**
 * Null selection denotes a command; non-null selection denotes a mutually exclusive choice. [destructive] draws the
 * row in the error colour. [emojiLabel] draws custom emoji artwork in a label that quotes a chat or person name.
 * [closesMenu] false keeps the menu open, for a row that swaps the menu's content, such as a custom value editor,
 * or for a choice in a menu that holds more than one choice group. [sectionLabel] starts a group at this row: a
 * divider separates it from earlier rows and the label names it.
 */
data class WhiteNoiseMenuItem(
    val label: String,
    val onClick: () -> Unit,
    @param:DrawableRes val icon: Int? = null,
    val selected: Boolean? = null,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val modifier: Modifier = Modifier,
    val onOrigin: ((Rect?) -> Unit)? = null,
    val emojiLabel: Boolean = false,
    val closesMenu: Boolean = true,
    val sectionLabel: String? = null,
)

private val MenuIconSize = 24.dp
private val MenuSectionGap = Dimens.spaceXs
