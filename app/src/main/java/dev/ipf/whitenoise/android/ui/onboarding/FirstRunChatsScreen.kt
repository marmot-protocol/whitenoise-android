package dev.ipf.whitenoise.android.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.state.FirstRunAction
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.account.AccountAvatarButton
import dev.ipf.whitenoise.android.ui.chats.ChatsNewMessageFabContent
import dev.ipf.whitenoise.android.ui.chats.FirstRunEmptyChats
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.settings.LearnWhiteNoiseScreen
import dev.ipf.whitenoise.android.ui.settings.SupportContent
import dev.ipf.whitenoise.android.ui.settings.SupportRelayState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

private enum class FirstRunPage { Chats, Learn, Support, SignIn }

/** The ordinary empty Chats content is usable before the app has a messaging profile. */
@Composable
@Suppress("FunctionNaming")
internal fun FirstRunChatsScreen(
    appState: WhiteNoiseAppState,
    nickname: String,
) {
    val setup = appState.firstRunChats
    var page by rememberSaveable { mutableStateOf(FirstRunPage.Chats) }
    var action by rememberSaveable { mutableStateOf(setup.pendingAction) }
    var editName by rememberSaveable { mutableStateOf(false) }
    val openChats = { page = FirstRunPage.Chats }
    BackHandler(enabled = page != FirstRunPage.Chats) { openChats() }
    when (page) {
        FirstRunPage.Chats ->
            FirstRunChatsContent(
                nickname = nickname,
                nicknameEditable = setup.nicknameEditable,
                onEditName = { editName = true },
                onSignIn = {
                    setup.enteringSignIn()
                    page = FirstRunPage.SignIn
                },
                onNewChat = { action = FirstRunAction.NewChat },
                onInvite = { action = FirstRunAction.Invite },
                onHelp = { support -> page = if (support) FirstRunPage.Support else FirstRunPage.Learn },
            )
        FirstRunPage.Learn ->
            LearnWhiteNoiseScreen(onBack = openChats, onShareProfile = { action = FirstRunAction.Invite })
        FirstRunPage.Support ->
            SupportContent(
                hasAccount = false,
                hasExistingChat = false,
                relayState = SupportRelayState.Unavailable,
                busy = setup.connecting,
                onBack = openChats,
                onStart = { action = FirstRunAction.Support },
                onRelays = {},
                onRetry = {},
                canStartWithoutAccount = true,
            )
        FirstRunPage.SignIn -> OnboardingScreen(appState, onBackFromSignIn = openChats)
    }
    if (editName) {
        FirstRunNicknameDialog(
            nickname = nickname,
            onDismiss = { editName = false },
            onSave = {
                setup.updateNickname(it)
                editName = false
            },
        )
    }
    action?.let { requestedAction ->
        FirstRunConnectionDialog(
            nickname = nickname,
            nicknameEditable = setup.nicknameEditable,
            connecting = setup.connecting,
            failed = setup.failed,
            onConnect = { name ->
                setup.updateNickname(name)
                appState.connectFirstRun(requestedAction)
            },
            onDismiss = { action = null },
        )
    }
}

/**
 * Stateless first-run Chats: the same empty view a new profile sees, with the suggested name's avatar in the
 * top bar and Sign in or restore as the bar's action.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun FirstRunChatsContent(
    nickname: String,
    nicknameEditable: Boolean,
    onEditName: () -> Unit,
    onSignIn: () -> Unit,
    onNewChat: () -> Unit,
    onInvite: () -> Unit,
    onHelp: (Boolean) -> Unit,
) {
    WhiteNoiseScaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    AccountAvatarButton(
                        title = nickname,
                        seed = nickname,
                        pictureUrl = null,
                        size = FIRST_RUN_AVATAR_SIZE,
                        touchTargetSize = FIRST_RUN_AVATAR_TOUCH_TARGET,
                        actionDescription = stringResource(R.string.first_run_edit_nickname),
                        onClick = { if (nicknameEditable) onEditName() },
                        modifier = Modifier.padding(start = WhiteNoiseSpacing.Related),
                    )
                },
                actions = {
                    TextButton(onClick = onSignIn) { Text(stringResource(R.string.first_run_sign_in_or_restore)) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
            )
        },
        floatingActionButton = { ChatsNewMessageFabContent(missingRelays = false, onClick = onNewChat) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            FirstRunEmptyChats(onCreate = onNewChat, onHelp = onHelp, onInvite = onInvite)
        }
    }
}

private val FIRST_RUN_AVATAR_SIZE = 40.dp
private val FIRST_RUN_AVATAR_TOUCH_TARGET = 48.dp

/** Edits the local nickname; Save stays disabled until the name is valid. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunNicknameDialog(
    nickname: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val field = rememberTextFieldState(nickname)
    val name = ProfileSanitizer.displayName(field.text.toString())
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.first_run_edit_nickname)) },
        text = {
            WhiteNoiseTextField(
                state = field,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.first_run_nickname)) },
                lineLimits = TextFieldLineLimits.SingleLine,
            )
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.cancel)) } },
        confirmButton = {
            TextButton({ name?.let(onSave) }, enabled = name != null) { Text(stringResource(R.string.save)) }
        },
    )
}

/** Confirms first-run setup before a social action, with the name it publishes, and shows its pending or failed state. */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun FirstRunConnectionDialog(
    nickname: String,
    nicknameEditable: Boolean,
    connecting: Boolean,
    failed: Boolean,
    onConnect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val field = rememberTextFieldState(nickname)
    val name = if (nicknameEditable) ProfileSanitizer.displayName(field.text.toString()) else nickname
    val detail =
        when {
            connecting -> R.string.first_run_connection_pending
            failed -> R.string.first_run_connection_failed
            else -> R.string.first_run_connect_detail
        }
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        dismissEnabled = { !connecting },
        title = { Text(stringResource(if (connecting) R.string.connecting else R.string.first_run_connect_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related)) {
                if (connecting) CircularProgressIndicator(Modifier.size(24.dp))
                Text(stringResource(detail))
                WhiteNoiseTextField(
                    state = field,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = nicknameEditable && !connecting,
                    label = { Text(stringResource(R.string.first_run_nickname)) },
                    lineLimits = TextFieldLineLimits.SingleLine,
                )
            }
        },
        dismissButton = {
            val label = if (failed) R.string.close else R.string.cancel
            TextButton(onDismiss, enabled = !connecting) { Text(stringResource(label)) }
        },
        confirmButton = {
            val label = if (failed) R.string.retry else R.string.first_run_connect
            TextButton({ name?.let(onConnect) }, enabled = !connecting && name != null) { Text(stringResource(label)) }
        },
    )
}
