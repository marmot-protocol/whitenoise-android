@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.size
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

/**
 * The reset's touch target: as wide as the empty gap before the switch allows at 360dp beside the longest
 * title (Wide group messages), and the full 48dp tall.
 */
private val ScopedResetTouchWidth = 40.dp
private val ScopedResetTouchHeight = 48.dp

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
        modifier =
            Modifier
                .testTag(scopedSettingResetTag(rowTag))
                .size(width = ScopedResetTouchWidth, height = ScopedResetTouchHeight),
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_settings_backup_restore),
            contentDescription = resetDescription,
            modifier = Modifier.size(ScopedResetIconSize),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.dimmedUnless(toggle.enabled),
        )
    }
}
