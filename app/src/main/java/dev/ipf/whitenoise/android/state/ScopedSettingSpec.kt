package dev.ipf.whitenoise.android.state

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import dev.ipf.whitenoise.android.R

/** One value a scoped setting offers in its picker, named by [label]. */
internal class ScopedSettingOption<T : Any>(
    val value: T,
    @param:StringRes val label: Int,
)

/** The On and Off options of a boolean setting. */
internal val ON_OFF_OPTIONS: List<ScopedSettingOption<Boolean>> =
    listOf(
        ScopedSettingOption(true, R.string.setting_on),
        ScopedSettingOption(false, R.string.setting_off),
    )

/**
 * An open account or chat editor: Default ([onSelect] with null) inherits [parent]; any value is stored here. With
 * [appState] an editor can leave out what this device cannot do.
 */
internal class ScopedSettingEditRequest<T : Any>(
    val explicit: T?,
    val parent: ResolvedSetting<T>,
    val onDismiss: () -> Unit,
    val onSelect: (T?) -> Unit,
    val appState: WhiteNoiseAppState? = null,
)

/**
 * The editor of a value no fixed option list holds, such as a language or a shortcut list. [label] names one value in
 * rows and beside Default; [Editor] replaces the shared picker and must offer Default as its first choice.
 */
internal interface ScopedSettingEditor<T : Any> {
    /** The name of [value] in rows and beside Default. */
    @Composable
    fun label(value: T): String

    /** The full editor for [request], offering Default first. */
    @Suppress("FunctionNaming")
    @Composable
    fun Editor(request: ScopedSettingEditRequest<T>)
}

/**
 * Everything the shared scoped-settings UI needs for one setting: its stored [key], the [title] and [icon] its rows
 * show, the [options] its picker offers (or an [editor] for values a list cannot hold), the one-line [description]
 * under the picker, the [explanation] a long press shows, the Settings search [aliases], and the legacy [migration]
 * it imports once. [groupsOnly] hides the chat row in direct messages. [afterSave] runs after each committed save at
 * any level, for state elsewhere that must follow the new value.
 */
internal class ScopedSettingSpec<T : Any>(
    val key: SettingKey<T>,
    @param:StringRes val title: Int,
    @param:DrawableRes val icon: Int,
    val options: List<ScopedSettingOption<T>> = emptyList(),
    val editor: ScopedSettingEditor<T>? = null,
    @param:StringRes val description: Int? = null,
    @param:StringRes val explanation: Int? = null,
    @param:StringRes val aliases: Int? = null,
    val migration: ScopedSettingsMigration? = null,
    val groupsOnly: Boolean = false,
    val afterSave: (suspend WhiteNoiseAppState.() -> Unit)? = null,
) {
    /** The option naming [value], or null when only the [editor] can name it. */
    fun optionFor(value: T): ScopedSettingOption<T>? = options.firstOrNull { it.value == value }
}
