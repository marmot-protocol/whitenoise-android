@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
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

/** The test tag of the separate reset-to-default action row underneath a boolean scoped switch tagged [rowTag]. */
internal fun scopedSettingResetTag(rowTag: String): String = "$rowTag.reset"

/** State for a direct boolean scoped setting rendered as a one-tap switch with a separate reset action. */
internal class ScopedBooleanSwitchState(
    val checked: Boolean,
    val parentValue: Boolean,
    val customizedChats: Int = 0,
    val enabled: Boolean = true,
    val onToggle: (Boolean) -> Unit,
    val onResetToDefault: () -> Unit,
)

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
    val booleanState: ScopedBooleanSwitchState? = null,
)

/** The row state of this setting resolved at one level. */
@Composable
internal fun <T : Any> ScopedSettingSpec<T>.rowState(
    resolved: ResolvedSetting<T>,
    level: SettingLevel,
    booleanState: ScopedBooleanSwitchState? = null,
): ScopedSettingRowState =
    ScopedSettingRowState(
        spec = this,
        label = valueLabel(resolved.value),
        source = resolved.source,
        level = level,
        setHere = resolved.explicitValue != null,
        booleanState = booleanState,
    )

/**
 * Adds a scoped setting row to a [SettingsGroup]. Direct boolean settings render as a full-row one-tap switch
 * with a separate reset-to-default action underneath while overridden; other settings render as a link row.
 */
internal fun SettingsGroupScope.scopedSettingRow(
    state: ScopedSettingRowState,
    tag: String,
    onOpen: () -> Unit,
) {
    val toggle = state.booleanState
    if (toggle != null) {
        scopedBooleanSwitchRows(state, toggle, tag)
    } else {
        scopedLinkRow(state, tag, onOpen)
    }
}

/** A direct on/off scoped setting: one-tap full-row switch, plus a separate reset row underneath when overridden. */
private fun SettingsGroupScope.scopedBooleanSwitchRows(
    state: ScopedSettingRowState,
    toggle: ScopedBooleanSwitchState,
    tag: String,
) {
    val spec = state.spec
    row(spec.key.id) { context ->
        val scope = stringResource(state.scopeLabel)
        val onOff = state.label
        // When set here, the merged subtitle already names the scope, so TalkBack reads it once.
        val inherited = stringResource(state.inheritedLabel)
        val spokenState =
            if (state.setHere) onOff else stringResource(R.string.setting_value_with_detail, onOff, inherited)
        val count = toggle.customizedChats
        val customized =
            if (count > 0) {
                pluralStringResource(R.plurals.setting_customized_in_chats, count, count)
            } else {
                null
            }
        val details = listOfNotNull(scope.takeIf { state.setHere }, customized)
        val subtitle = details.takeIf { it.isNotEmpty() }?.joinToString("\n")
        SettingsSwitch(
            context = context,
            title = stringResource(spec.title),
            // The chooser dialog used to show the description; long press keeps it reachable for switches.
            explanation = (spec.explanation ?: spec.description)?.let { stringResource(it) },
            checked = toggle.checked,
            onCheckedChange = toggle.onToggle,
            subtitle = subtitle,
            enabled = toggle.enabled,
            modifier = Modifier.testTag(tag).semantics { stateDescription = spokenState },
            leading = { SettingsLeadingIcon(spec.icon) },
        )
    }
    if (state.setHere) {
        row("${spec.key.id}.reset") { context ->
            val defaultTitle = scopedDefaultTitle(state.level)
            val parentLabel = stringResource(if (toggle.parentValue) R.string.setting_on else R.string.setting_off)
            val settingTitle = stringResource(spec.title)
            val resetDescription =
                stringResource(R.string.setting_reset_to_default_cd, defaultTitle, settingTitle, parentLabel)
            SettingsAction(
                context = context,
                title = defaultTitle,
                subtitle = parentLabel,
                onClick = toggle.onResetToDefault,
                enabled = toggle.enabled,
                modifier =
                    Modifier
                        .testTag(scopedSettingResetTag(tag))
                        .semantics { contentDescription = resetDescription },
                leading = { SettingsLeadingIcon(R.drawable.ic_editor_undo) },
            )
        }
    }
}

/** A settings row gives its effective value one quiet supporting line and marks only saved overrides. */
private fun SettingsGroupScope.scopedLinkRow(
    state: ScopedSettingRowState,
    tag: String,
    onOpen: () -> Unit,
) {
    val spec = state.spec
    row(spec.key.id) { context ->
        val scope = stringResource(state.scopeLabel)
        val inheritedLabel = stringResource(state.inheritedLabel)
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

/** Names the scope that owns an override. */
private val ScopedSettingRowState.scopeLabel: Int
    get() = if (level == SettingLevel.Chat) R.string.setting_this_chat else R.string.setting_this_account

/** Names the scope supplying the effective value when this row follows a default. */
private val ScopedSettingRowState.inheritedLabel: Int
    get() = if (source == SettingSource.Account) R.string.setting_from_account else R.string.setting_from_device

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
