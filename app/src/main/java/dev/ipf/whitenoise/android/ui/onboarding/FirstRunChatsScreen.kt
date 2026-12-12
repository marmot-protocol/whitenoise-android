package dev.ipf.whitenoise.android.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.randomProfilePseudonym
import dev.ipf.whitenoise.android.ui.chats.WelcomeAction
import dev.ipf.whitenoise.android.ui.common.RandomProfileNameButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

private enum class FirstRunPage { Chats, Find, SignIn }

/** The choices on the first-run page, in reading order. */
internal enum class FirstRunAction(
    @param:StringRes val title: Int,
    @param:DrawableRes val icon: Int?,
) {
    Find(R.string.first_run_find_people, R.drawable.ic_search),
    Share(R.string.first_run_share_contact, R.drawable.ic_settings_qr_code_2),
    Team(R.string.first_run_say_hi_team, R.drawable.ic_settings_chat_bubble_outline),
    SignIn(R.string.first_run_sign_in_existing, null),
    Retry(R.string.retry, R.drawable.ic_refresh),
}

/**
 * A fresh install opens on its suggested name with nothing created or published. The account is created, and its
 * profile published, only by a committing tap: Share, Say hi to the team, saving a new name, or opening a pasted or
 * scanned contact on the Find page. Each one then opens where it was headed once Chats appears. Opening Find or Sign
 * in creates nothing, so signing in to an existing account first leaves no trace of the suggested one.
 */
@Composable
@Suppress("FunctionNaming")
internal fun FirstRunChatsScreen(
    appState: WhiteNoiseAppState,
    nickname: String,
) {
    val setup = appState.firstRunChats
    var page by rememberSaveable { mutableStateOf(FirstRunPage.Chats) }
    BackHandler(enabled = page != FirstRunPage.Chats) { page = FirstRunPage.Chats }

    /** Creates the account, then Chats opens [action] or the [profile] contact. */
    fun commit(
        action: WelcomeAction?,
        profile: String? = null,
    ) {
        if (setup.connecting) return
        setup.queue(action?.name, profile)
        page = FirstRunPage.Chats
        appState.startFirstRunSetup()
    }

    when (page) {
        FirstRunPage.Chats ->
            FirstRunChatsContent(
                nickname = nickname,
                connecting = setup.connecting,
                failed = setup.failed && !setup.connecting,
                suggestName = appState::randomProfilePseudonym,
                onRename = { name ->
                    setup.updateNickname(name)
                    commit(null)
                },
            ) { action ->
                when (action) {
                    FirstRunAction.Find -> page = FirstRunPage.Find
                    FirstRunAction.Share -> commit(WelcomeAction.ShareProfile)
                    FirstRunAction.Team -> commit(WelcomeAction.Support)
                    FirstRunAction.SignIn -> if (!setup.connecting) page = FirstRunPage.SignIn
                    FirstRunAction.Retry -> appState.startFirstRunSetup()
                }
            }
        FirstRunPage.Find ->
            FirstRunFindPage(
                resolve = { raw -> firstRunContact(raw, appState::accountIdHexForMention) },
                onBack = { page = FirstRunPage.Chats },
                onContact = { contact -> commit(null, contact) },
                onSearchByName = { commit(WelcomeAction.Search) },
            )
        FirstRunPage.SignIn -> OnboardingScreen(appState, onBackFromSignIn = { page = FirstRunPage.Chats })
    }
}

/**
 * Stateless first-run page: the suggested name with Change name, then Find people, Share your contact, Say hi to the
 * team and Sign in. While the account is being created a progress label replaces the choices; after a failure only
 * Retry and Sign in remain.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun FirstRunChatsContent(
    nickname: String,
    connecting: Boolean,
    failed: Boolean,
    suggestName: (String?) -> String,
    onRename: (String) -> Unit,
    onAction: (FirstRunAction) -> Unit,
) {
    var renaming by rememberSaveable { mutableStateOf(false) }
    WhiteNoiseScaffold(modifier = Modifier.fillMaxSize()) { padding ->
        Column(
            modifier =
                Modifier
                    .padding(padding)
                    .fillMaxSize()
                    .whiteNoiseVerticalScroll(rememberScrollState())
                    .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin, vertical = WhiteNoiseSpacing.Section),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Section, Alignment.CenterVertically),
        ) {
            val width = Modifier.widthIn(max = WhiteNoiseSizes.StatePageMaxWidth).fillMaxWidth()
            FirstRunGreeting(nickname, failed, width) { if (!connecting) renaming = true }
            Column(
                width,
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
            ) {
                when {
                    connecting -> FirstRunProgress()
                    failed -> FailedActions.forEach { FirstRunButton(it, onAction) }
                    else -> ReadyActions.forEach { FirstRunButton(it, onAction) }
                }
            }
        }
    }
    if (renaming) {
        FirstRunRenameDialog(
            nickname = nickname,
            suggestName = suggestName,
            onDismiss = { renaming = false },
        ) { name ->
            renaming = false
            onRename(name)
        }
    }
}

/** The White Noise mark and suggested name appear before the user creates or imports an account. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunGreeting(
    nickname: String,
    failed: Boolean,
    modifier: Modifier,
    onChangeName: () -> Unit,
) {
    Column(
        modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
    ) {
        Icon(
            painterResource(R.drawable.ic_white_noise_mark),
            contentDescription = stringResource(R.string.white_noise),
            modifier = Modifier.size(FIRST_RUN_MARK_WIDTH, FIRST_RUN_MARK_HEIGHT),
        )
        Text(
            stringResource(R.string.first_run_greeting, nickname),
            modifier = Modifier.fillMaxWidth().semantics { heading() },
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.headlineMedium,
        )
        Text(
            stringResource(
                if (failed) R.string.first_run_account_failed else R.string.first_run_change_name_detail,
            ),
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyLarge,
        )
        if (!failed) {
            TextButton(onClick = onChangeName, modifier = Modifier.testTag("first_run.change_name")) {
                Icon(
                    painterResource(R.drawable.ic_edit),
                    contentDescription = null,
                    modifier = Modifier.size(ButtonDefaults.IconSize),
                )
                Spacer(Modifier.width(WhiteNoiseSpacing.Related))
                Text(stringResource(R.string.first_run_change_name))
            }
        }
    }
}

/** One first-run choice: filled for the first, outlined for the next ones, and a text button for Sign in. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunButton(
    action: FirstRunAction,
    onAction: (FirstRunAction) -> Unit,
) {
    val modifier = Modifier.fillMaxWidth().testTag("first_run.${action.name.lowercase()}")
    val label: @Composable () -> Unit = {
        action.icon?.let {
            Icon(painterResource(it), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
            Spacer(Modifier.width(WhiteNoiseSpacing.Related))
        }
        Text(stringResource(action.title), textAlign = TextAlign.Center)
    }
    when (action) {
        FirstRunAction.Find, FirstRunAction.Retry -> WhiteNoiseButton({ onAction(action) }, modifier) { label() }
        FirstRunAction.SignIn -> TextButton({ onAction(action) }, modifier) { label() }
        else -> WhiteNoiseOutlinedButton({ onAction(action) }, modifier) { label() }
    }
}

/** Shown in place of the choices while the account is being created. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunProgress() {
    CircularProgressIndicator()
    Text(
        stringResource(R.string.first_run_setting_up),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodyMedium,
    )
}

/** Edits the suggested name; Save creates the account with the new name. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunRenameDialog(
    nickname: String,
    suggestName: (String?) -> String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val name: TextFieldState = rememberTextFieldState(nickname)

    // Saving publishes the account, so only a new name counts; Cancel keeps the suggestion unpublished.
    fun changedName() = ProfileSanitizer.displayName(name.text.toString())?.takeIf { it != nickname }
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.first_run_change_name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField)) {
                Text(stringResource(R.string.first_run_change_name_detail))
                WhiteNoiseTextField(
                    state = name,
                    modifier = Modifier.fillMaxWidth().testTag("first_run.name"),
                    label = { Text(stringResource(R.string.name)) },
                    trailingIcon = {
                        RandomProfileNameButton(enabled = true, onClick = {
                            name.setTextAndPlaceCursorAtEnd(suggestName(name.text.toString()))
                        })
                    },
                    keyboardOptions =
                        KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                    onKeyboardAction = { changedName()?.let(onSave) },
                    lineLimits = TextFieldLineLimits.SingleLine,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { changedName()?.let(onSave) }, enabled = changedName() != null) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

private val ReadyActions = listOf(FirstRunAction.Find, FirstRunAction.Share, FirstRunAction.Team, FirstRunAction.SignIn)
private val FailedActions = listOf(FirstRunAction.Retry, FirstRunAction.SignIn)
private val FIRST_RUN_MARK_WIDTH = 112.dp
private val FIRST_RUN_MARK_HEIGHT = 88.dp
