@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R

/** Smaller than a leading glyph so the reset reads as secondary to the switch it sits beside. */
private val ScopedResetIconSize = 20.dp

/** The compact reset beside an overridden switch; TalkBack names the default, the setting and the value it restores. */
@Composable
internal fun ScopedResetButton(
    state: ScopedSettingRowState,
    toggle: ScopedBooleanSwitchState,
    rowTag: String,
) {
    val defaultTitle = scopedDefaultTitle(state.level)
    val parentLabel = stringResource(if (toggle.parentValue) R.string.setting_on else R.string.setting_off)
    val settingTitle = stringResource(state.spec.title)
    val resetDescription = stringResource(R.string.setting_reset_to_default_cd, defaultTitle, settingTitle, parentLabel)
    IconButton(
        onClick = toggle.onResetToDefault,
        enabled = toggle.enabled,
        // In the list item's trailing slot the button lays out at 40dp; pin the full 48dp touch target.
        modifier = Modifier.testTag(scopedSettingResetTag(rowTag)).sizeIn(minWidth = 48.dp, minHeight = 48.dp),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_settings_backup_restore),
            contentDescription = resetDescription,
            modifier = Modifier.size(ScopedResetIconSize),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.dimmedUnless(toggle.enabled),
        )
    }
}
