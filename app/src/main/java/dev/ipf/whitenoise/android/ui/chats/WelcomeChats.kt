package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.StateContent
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** One row of the welcome page; every row has the same list style. */
internal enum class WelcomeAction(
    @param:StringRes val title: Int,
    @param:DrawableRes val icon: Int,
) {
    EditProfile(R.string.first_run_edit_profile, R.drawable.ic_edit),
    ShareProfile(R.string.first_run_share_profile, R.drawable.ic_settings_qr_code_2),
    Invite(R.string.new_message_invite_friend, R.drawable.ic_share),
    Support(R.string.chat_with_support, R.drawable.ic_settings_chat_bubble_outline),
    Learn(R.string.learn_white_noise, R.drawable.ic_help),
    SignIn(R.string.first_run_sign_in_or_restore, R.drawable.ic_settings_backup_restore),
    Retry(R.string.retry, R.drawable.ic_refresh),
}

/** Where the new profile stands: [Connecting] and [Failed] happen before it can message. */
internal enum class WelcomeSetup { Ready, Connecting, Failed }

/**
 * The empty Chats page for a profile with no conversations: a welcome that names the profile, then one list of
 * rows to customize and share it, invite someone, get help, or sign in to another profile. While [setup] is not
 * ready, only Sign in (and Retry after a failure) can run.
 */
@Composable
@Suppress("FunctionNaming")
internal fun WelcomeChats(
    name: String?,
    onAction: (WelcomeAction) -> Unit,
    modifier: Modifier = Modifier,
    setup: WelcomeSetup = WelcomeSetup.Ready,
    scrollState: ScrollState = rememberScrollState(),
) {
    val ready = setup == WelcomeSetup.Ready
    Column(
        modifier =
            modifier
                .fillMaxSize()
                .whiteNoiseVerticalScroll(scrollState)
                .padding(vertical = WhiteNoiseSpacing.Section),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Section, Alignment.CenterVertically),
    ) {
        val width = Modifier.widthIn(max = WhiteNoiseSizes.StatePageMaxWidth).fillMaxWidth()
        StateContent(
            modifier = width.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
            title = stringResource(R.string.first_run_welcome_title),
            message =
                name?.let { stringResource(R.string.first_run_welcome_named, it) }
                    ?: stringResource(R.string.first_run_welcome_detail),
            progress = setup == WelcomeSetup.Connecting,
            progressLabel =
                when (setup) {
                    WelcomeSetup.Ready -> null
                    WelcomeSetup.Connecting -> stringResource(R.string.first_run_setting_up)
                    WelcomeSetup.Failed -> stringResource(R.string.first_run_setup_failed)
                },
        )
        Column(width, verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
            val profileRows =
                listOfNotNull(
                    WelcomeAction.Retry.takeIf { setup == WelcomeSetup.Failed },
                    WelcomeAction.EditProfile,
                    WelcomeAction.ShareProfile,
                    WelcomeAction.Invite,
                )
            SettingsGroup { profileRows.forEach { welcomeRow(it, ready || it == WelcomeAction.Retry, onAction) } }
            SettingsGroup {
                welcomeRow(WelcomeAction.Support, ready, onAction)
                welcomeRow(WelcomeAction.Learn, ready, onAction)
                welcomeRow(WelcomeAction.SignIn, setup != WelcomeSetup.Connecting, onAction)
            }
        }
    }
}

private fun SettingsGroupScope.welcomeRow(
    action: WelcomeAction,
    enabled: Boolean,
    onAction: (WelcomeAction) -> Unit,
) = row(action.name) { context ->
    SettingsLink(
        context,
        stringResource(action.title),
        { onAction(action) },
        enabled = enabled,
        leading = { SettingsLeadingIcon(action.icon) },
    )
}

/** Sign in or restore opens the Add profile sheet over Chats; [open] handles the other welcome rows. */
internal fun ChatListAccountSheets.welcomeActions(open: (WelcomeAction) -> Unit): (WelcomeAction) -> Unit =
    { action -> if (action == WelcomeAction.SignIn) addIdentityOpen = true else open(action) }
