@file:Suppress("MatchingDeclarationName") // The page is named for its composable; the enum lists its actions.

package dev.ipf.whitenoise.android.ui.chats

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.StateContent
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/** One welcome action. [Search] is the field above the rows; every other action is a row in the same list style. */
internal enum class WelcomeAction(
    @param:StringRes val title: Int,
    @param:DrawableRes val icon: Int,
) {
    Search(R.string.first_run_search_people, R.drawable.ic_search),
    EditProfile(R.string.first_run_edit_profile, R.drawable.ic_edit),
    ShareProfile(R.string.first_run_share_profile, R.drawable.ic_settings_qr_code_2),
    Invite(R.string.new_message_invite_friend, R.drawable.ic_share),
    ConnectAgent(R.string.first_run_connect_agent, R.drawable.ic_ai_agents),
    Support(R.string.chat_with_support, R.drawable.ic_settings_chat_bubble_outline),
    Learn(R.string.learn_white_noise, R.drawable.ic_help),
    SignIn(R.string.first_run_sign_in_or_restore, R.drawable.ic_settings_backup_restore),
    Retry(R.string.retry, R.drawable.ic_refresh),
}

private val PeopleRows =
    listOf(WelcomeAction.EditProfile, WelcomeAction.ShareProfile, WelcomeAction.Invite, WelcomeAction.ConnectAgent)
private val HelpRows = listOf(WelcomeAction.Support, WelcomeAction.Learn, WelcomeAction.SignIn)
private val FailedRows = listOf(WelcomeAction.Retry, WelcomeAction.SignIn)

/**
 * The empty Chats page for a profile with no conversations. An account the app [created] on first launch leads with
 * "Your account is ready" and the name others see; any other account names who is signed in. A people search and one
 * list style for every other action follow. When the account could not be created ([failed]) the page offers only
 * Retry and Sign in.
 */
@Composable
@Suppress("FunctionNaming")
internal fun WelcomeChats(
    name: String?,
    onAction: (WelcomeAction, Rect?) -> Unit,
    modifier: Modifier = Modifier,
    created: Boolean = false,
    failed: Boolean = false,
    scrollState: ScrollState = rememberScrollState(),
) {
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
        val title = if (created && !failed) R.string.first_run_account_ready_title else R.string.first_run_welcome_title
        StateContent(
            modifier = width.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
            title = stringResource(title),
            message =
                when {
                    failed -> stringResource(R.string.first_run_account_failed)
                    name == null -> stringResource(R.string.first_run_account_ready)
                    created -> stringResource(R.string.first_run_account_created, name)
                    else -> stringResource(R.string.first_run_account_named, name)
                },
        )
        Column(width, verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
            if (failed) {
                SettingsGroup { FailedRows.forEach { welcomeRow(it, onAction) } }
            } else {
                WelcomeSearch { origin -> onAction(WelcomeAction.Search, origin) }
                SettingsGroup { PeopleRows.forEach { welcomeRow(it, onAction) } }
                SettingsGroup { HelpRows.forEach { welcomeRow(it, onAction) } }
            }
        }
    }
}

/** Looks like New Message's search field and opens it, with the field focused, from where it was tapped. */
@Composable
@Suppress("FunctionNaming")
private fun WelcomeSearch(onOpen: (Rect?) -> Unit) {
    val (origin, open) = rememberMeasuredControlClick(onOpen)
    Surface(
        onClick = open,
        modifier =
            Modifier
                .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                .then(origin)
                .fillMaxWidth()
                .heightIn(min = SEARCH_HEIGHT.dp)
                .semantics { role = Role.Button }
                .testTag("welcome.search"),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = amoledOutlineBorder(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = SEARCH_INSET.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val tint = MaterialTheme.colorScheme.onSurfaceVariant
            Icon(painterResource(R.drawable.ic_search), contentDescription = null, tint = tint)
            Text(
                text = stringResource(WelcomeAction.Search.title),
                modifier = Modifier.padding(start = SEARCH_INSET.dp, top = SEARCH_INSET.dp, bottom = SEARCH_INSET.dp),
                color = tint,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** One welcome action as a settings link row with its icon. */
private fun SettingsGroupScope.welcomeRow(
    action: WelcomeAction,
    onAction: (WelcomeAction, Rect?) -> Unit,
) = row(action.name) { context ->
    SettingsLink(
        context,
        stringResource(action.title),
        { onAction(action, null) },
        leading = { SettingsLeadingIcon(action.icon) },
    )
}

/** Sign in or restore opens the Add profile sheet on its key entry; [open] handles the other welcome actions. */
internal fun ChatListAccountSheets.welcomeActions(open: (WelcomeAction) -> Unit): (WelcomeAction) -> Unit =
    { action ->
        if (action == WelcomeAction.SignIn) {
            addIdentitySignsIn = true
            addIdentityOpen = true
        } else {
            open(action)
        }
    }

private const val SEARCH_HEIGHT = 48
private const val SEARCH_INSET = 12
