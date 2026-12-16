@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.ScopedSettingSpec
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.settingForDevice
import dev.ipf.whitenoise.android.state.updateSetting
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog
import dev.ipf.whitenoise.android.ui.theme.Dimens

/** Size of the source icon after a value; it follows the value text rather than the row's leading icon. */
private val SourceIconSize = 16.dp

/** Space between a value, its source icon and the customized-chats count. */
private val SourceIconGap = Dimens.spaceXs

/** Where a value comes from as an icon: the phone for the device, the person for the account, a bubble for a chat. */
@DrawableRes
internal fun settingSourceIcon(source: SettingSource): Int =
    when (source) {
        SettingSource.Factory, SettingSource.Device -> R.drawable.ic_device
        SettingSource.Account -> R.drawable.ic_person
        SettingSource.Chat -> R.drawable.ic_chat
    }

/** What TalkBack reads for [settingSourceIcon]. */
@StringRes
internal fun settingSourceDescription(source: SettingSource): Int =
    when (source) {
        SettingSource.Factory, SettingSource.Device -> R.string.setting_from_device
        SettingSource.Account -> R.string.setting_from_account
        SettingSource.Chat -> R.string.setting_this_chat
    }

/** The icon of the level [source] names, read by TalkBack as that level. */
@Composable
internal fun ScopedSourceIcon(
    source: SettingSource,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Icon(
        painter = painterResource(settingSourceIcon(source)),
        contentDescription = stringResource(settingSourceDescription(source)),
        modifier = modifier.size(SourceIconSize),
        tint = tint,
    )
}

/** The name of [value] in rows and beside Default: its option label, else the editor's name for it. */
@Composable
internal fun <T : Any> ScopedSettingSpec<T>.valueLabel(value: T): String {
    val option = optionFor(value)
    return when {
        option != null -> stringResource(option.label)
        editor != null -> editor.label(value)
        else -> value.toString()
    }
}

/**
 * One scoped setting's row at one level: its [label] and the icon of the level the value comes from, set at this
 * level ([setHere]) or inherited. [customizedChats] counts chats of an account that chose their own value.
 */
internal class ScopedSettingRowState(
    val spec: ScopedSettingSpec<*>,
    val label: String,
    val source: SettingSource,
    val setHere: Boolean,
    val customizedChats: Int = 0,
)

/** The row state of this setting resolved at one level. */
@Composable
internal fun <T : Any> ScopedSettingSpec<T>.rowState(
    resolved: ResolvedSetting<T>,
    customizedChats: Int = 0,
): ScopedSettingRowState =
    ScopedSettingRowState(
        spec = this,
        label = valueLabel(resolved.value),
        source = resolved.source,
        setHere = resolved.explicitValue != null,
        customizedChats = customizedChats,
    )

/**
 * The shared row of a scoped setting at the account or in a chat. An inherited value is muted beside its source icon;
 * a value set here keeps normal emphasis with a highlighted icon. Tapping opens [ScopedSettingPicker].
 */
internal fun SettingsGroupScope.scopedSettingRow(
    state: ScopedSettingRowState,
    tag: String,
    onOpen: () -> Unit,
) {
    val spec = state.spec
    row(spec.key.id) { context ->
        SettingsLink(
            context = context,
            title = stringResource(spec.title),
            explanation = spec.explanation?.let { stringResource(it) },
            onClick = onOpen,
            modifier = Modifier.testTag(tag),
            leading = { SettingsLeadingIcon(spec.icon) },
            supportingContent = { ScopedSettingValueLine(state) },
        )
    }
}

/** Shows the device switch whose value accounts and chats inherit. */
@Composable
internal fun ScopedDeviceSwitch(
    context: SettingsRowContext,
    appState: WhiteNoiseAppState,
    spec: ScopedSettingSpec<Boolean>,
    tag: String,
    @StringRes subtitle: Int? = spec.description,
) {
    SettingsSwitch(
        context = context,
        title = stringResource(spec.title),
        explanation = spec.explanation?.let { stringResource(it) },
        checked = appState.settingForDevice(spec.key).value,
        subtitle = subtitle?.let { stringResource(it) },
        modifier = Modifier.testTag(tag),
        onCheckedChange = { appState.updateSetting(spec.key, SettingScope.Device, it) },
        leading = { SettingsLeadingIcon(spec.icon) },
    )
}

/** The value, its source icon and the customized-chat count under a scoped setting row. */
@Composable
private fun ScopedSettingValueLine(state: ScopedSettingRowState) {
    val scheme = MaterialTheme.colorScheme
    val muted = scheme.onSurfaceVariant
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SourceIconGap),
    ) {
        Text(
            text = state.label,
            modifier = Modifier.weight(1f, fill = false),
            color = if (state.setHere) scheme.onSurface else muted,
        )
        ScopedSourceIcon(state.source, if (state.setHere) scheme.primary else muted)
        val customized = state.customizedChats
        if (customized > 0) {
            val description = pluralStringResource(R.plurals.setting_customized_in_chats, customized, customized)
            Row(
                modifier =
                    Modifier
                        .padding(start = Dimens.spaceSm)
                        .clearAndSetSemantics { contentDescription = description },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(SourceIconGap),
            ) {
                Icon(painterResource(R.drawable.ic_chat), null, Modifier.size(SourceIconSize), tint = muted)
                Text(customized.toString(), color = muted)
            }
        }
    }
}

/** Opens [spec]'s own editor when it has one, else the shared [ScopedChoiceDialog]. */
@Composable
internal fun <T : Any> ScopedSettingPicker(
    spec: ScopedSettingSpec<T>,
    request: ScopedSettingEditRequest<T>,
) {
    val editor = spec.editor
    if (editor != null) {
        editor.Editor(request)
    } else {
        ScopedChoiceDialog(spec, request)
    }
}

/** The visible label and source cue shared by Default rows in a dialog or on an editor page. */
internal class ScopedDefaultChoice(
    val title: String,
    val accessibilityLabel: String? = null,
    val trailing: (@Composable () -> Unit)? = null,
)

/** Labels an inherited value and announces its source once, through the row's accessibility label. */
@Composable
internal fun scopedDefaultChoice(
    valueLabel: String,
    source: SettingSource?,
): ScopedDefaultChoice {
    val title = stringResource(R.string.setting_default_value, valueLabel)
    if (source == null) return ScopedDefaultChoice(title)
    val sourceLabel = stringResource(settingSourceDescription(source))
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    return ScopedDefaultChoice(title, "$title, $sourceLabel") {
        ScopedSourceIcon(source, tint, Modifier.clearAndSetSemantics {})
    }
}

/**
 * The shared picker of one level: Default first, naming the inherited value beside its source icon, then each option.
 * Default stores nothing so the level follows its parent again; any option is stored at this level.
 */
@Composable
internal fun <T : Any> ScopedChoiceDialog(
    spec: ScopedSettingSpec<T>,
    request: ScopedSettingEditRequest<T>,
) {
    val parent = request.parent
    val defaultChoice = scopedDefaultChoice(spec.valueLabel(parent.value), parent.source)
    val labels = spec.options.associate { it.value to stringResource(it.label) }
    val description = spec.description?.let { stringResource(it) }
    ChoiceDialog<T?>(
        title = stringResource(spec.title),
        values = listOf(null) + spec.options.map { it.value },
        selected = request.explicit,
        label = { value -> value?.let(labels::getValue) ?: defaultChoice.title },
        supportingText = description.takeUnless { spec.describeBeforeChoices },
        introductoryText = description.takeIf { spec.describeBeforeChoices },
        trailing = { value -> defaultChoice.trailing.takeIf { value == null } },
        accessibilityLabel = { value -> defaultChoice.accessibilityLabel.takeIf { value == null } },
        onDismiss = request.onDismiss,
        onSelect = { value ->
            request.onDismiss()
            request.onSelect(value)
        },
    )
}
