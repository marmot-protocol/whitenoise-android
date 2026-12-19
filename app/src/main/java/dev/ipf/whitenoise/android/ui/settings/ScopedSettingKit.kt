@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ResolvedSetting
import dev.ipf.whitenoise.android.state.ScopedSettingEditRequest
import dev.ipf.whitenoise.android.state.ScopedSettingSpec
import dev.ipf.whitenoise.android.state.SettingLevel
import dev.ipf.whitenoise.android.state.SettingScope
import dev.ipf.whitenoise.android.state.SettingSource
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.settingForDevice
import dev.ipf.whitenoise.android.state.updateSetting
import dev.ipf.whitenoise.android.ui.common.ChoiceDialog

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

/** The effective [label] of [spec] and whether this [level] holds a choice of its own. */
internal class ScopedSettingRowState(
    val spec: ScopedSettingSpec<*>,
    val label: String,
    val source: SettingSource,
    val level: SettingLevel,
    val setHere: Boolean,
)

/** The row state of this setting resolved at one level. */
@Composable
internal fun <T : Any> ScopedSettingSpec<T>.rowState(
    resolved: ResolvedSetting<T>,
    level: SettingLevel,
): ScopedSettingRowState =
    ScopedSettingRowState(
        spec = this,
        label = valueLabel(resolved.value),
        source = resolved.source,
        level = level,
        setHere = resolved.explicitValue != null,
    )

/** A settings row gives its effective value one quiet supporting line and marks only saved overrides. */
internal fun SettingsGroupScope.scopedSettingRow(
    state: ScopedSettingRowState,
    tag: String,
    onOpen: () -> Unit,
) {
    val spec = state.spec
    row(spec.key.id) { context ->
        val scopeLabel =
            if (state.level == SettingLevel.Chat) R.string.setting_this_chat else R.string.setting_this_account
        val scope = stringResource(scopeLabel)
        val inheritedFrom =
            if (state.source == SettingSource.Account) R.string.setting_from_account else R.string.setting_from_device
        val inheritedLabel = stringResource(inheritedFrom)
        SettingsLink(
            context = context,
            title = stringResource(spec.title),
            explanation = spec.explanation?.let { stringResource(it) },
            onClick = onOpen,
            modifier = Modifier.testTag(tag).semantics { if (!state.setHere) stateDescription = inheritedLabel },
            leading = { SettingsLeadingIcon(spec.icon) },
            value =
                if (state.setHere) {
                    stringResource(R.string.setting_value_with_detail, state.label, scope)
                } else {
                    state.label
                },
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

/** Names the default a choice will follow at the level being edited. */
@Composable
internal fun scopedDefaultTitle(level: SettingLevel): String =
    stringResource(
        when (level) {
            SettingLevel.Chat -> R.string.setting_use_account_default
            SettingLevel.Account -> R.string.setting_use_device_default
            SettingLevel.Device -> R.string.setting_use_theme_colors
        },
    )

/** The value following the parent, with the account editor's optional override count on its own line. */
@Composable
internal fun <T : Any> scopedDefaultSubtitle(
    request: ScopedSettingEditRequest<T>,
    valueLabel: String,
): String =
    if (request.customizedChats == 0) {
        valueLabel
    } else {
        valueLabel + "\n" +
            pluralStringResource(
                R.plurals.setting_customized_in_chats,
                request.customizedChats,
                request.customizedChats,
            )
    }

/**
 * The shared picker shows the default and its current value first, followed by explicit choices.
 * Default stores nothing so the level follows its parent again; any option is stored at this level.
 */
@Composable
internal fun <T : Any> ScopedChoiceDialog(
    spec: ScopedSettingSpec<T>,
    request: ScopedSettingEditRequest<T>,
) {
    val defaultTitle = scopedDefaultTitle(request.level)
    val defaultSubtitle = scopedDefaultSubtitle(request, spec.valueLabel(request.parent.value))
    val labels = spec.options.associate { it.value to stringResource(it.label) }
    val description = spec.description?.let { stringResource(it) }
    ChoiceDialog<T?>(
        title = stringResource(spec.title),
        values = listOf(null) + spec.options.map { it.value },
        selected = request.explicit,
        label = { value -> value?.let(labels::getValue) ?: defaultTitle },
        subtitle = { value -> defaultSubtitle.takeIf { value == null } },
        rowModifier = { value ->
            val option = value?.let(spec.key.codec::encode) ?: "default"
            Modifier.testTag("scoped_setting.${spec.key.id}.option.$option")
        },
        supportingText = description.takeUnless { spec.describeBeforeChoices },
        introductoryText = description.takeIf { spec.describeBeforeChoices },
        onDismiss = request.onDismiss,
        onSelect = { value ->
            request.onDismiss()
            request.onSelect(value)
        },
    )
}
