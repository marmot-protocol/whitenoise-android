package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.trackWhiteNoiseHeader
import dev.ipf.whitenoise.android.ui.settings.LocalSettingsNativeViewport
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold

/**
 * Full roster destination: the Members title over a plain back arrow, with no top-bar actions and no
 * add-members affordance — adding members belongs to the group info screen alone. The caller retains
 * its native renderer and controller-owned selection and mutations. The roster is lazy, so opening a
 * large group composes only the rows on screen; [roster] measures the list as its viewport and outline.
 */
@Suppress("FunctionNaming")
@Composable
internal fun GroupMembersScreen(
    onBack: () -> Unit,
    listState: LazyListState,
    roster: GroupMemberRosterSurface,
    feedback: @Composable () -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    SettingsScaffold(title = stringResource(R.string.members), onBack = onBack) {
        Column(Modifier.fillMaxSize().testTag("chat_info.members_screen")) {
            feedback()
            CompositionLocalProvider(LocalSettingsNativeViewport provides roster.viewport) {
                WhiteNoiseLazyColumn(
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .then(roster.modifier)
                            .trackWhiteNoiseHeader(listState)
                            .testTag("chat_info.members_list"),
                    state = listState,
                    contentPadding = PaddingValues(bottom = 24.dp),
                    content = content,
                )
            }
        }
    }
}
