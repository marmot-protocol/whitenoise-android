package dev.ipf.whitenoise.android.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.state.FirstRunChats
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.randomProfilePseudonym
import dev.ipf.whitenoise.android.ui.chats.WelcomeAction
import dev.ipf.whitenoise.android.ui.common.RandomProfileNameButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.Settings
import dev.ipf.whitenoise.android.ui.settings.LearnWhiteNoiseScreen
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

private enum class FirstRunPage { Chats, Find, Learn, SignIn, Settings }

/** The choices on the first-run page, in reading order. */
internal enum class FirstRunAction(
    @param:StringRes val title: Int,
    @param:DrawableRes val icon: Int,
) {
    Find(R.string.first_run_find_people, R.drawable.ic_search),
    Share(R.string.first_run_share_contact, R.drawable.ic_settings_qr_code_2),
    Learn(R.string.first_run_quick_tour, R.drawable.ic_help),
    Team(R.string.first_run_say_hi_team, R.drawable.ic_settings_chat_bubble_outline),
    SignIn(R.string.first_run_sign_in_existing, R.drawable.ic_settings_key),
    Retry(R.string.retry, R.drawable.ic_refresh),
}

/**
 * A fresh install opens on its suggested name with nothing created or published. The account is created, and its
 * profile published, only by a committing tap: Share, Chat with the team, opening a pasted or
 * scanned contact or searching by name on the Find page. Opening Find, Learn, Settings or Sign in creates nothing.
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
                retryDestination = setup.retryDestination(),
                suggestName = appState::randomProfilePseudonym,
                onSettings = { if (!setup.connecting) page = FirstRunPage.Settings },
                onRename = setup::updateNickname,
            ) { action ->
                if (setup.connecting) return@FirstRunChatsContent
                when (action) {
                    FirstRunAction.Find -> page = FirstRunPage.Find
                    FirstRunAction.Share -> commit(WelcomeAction.ShareProfile)
                    FirstRunAction.Learn -> page = FirstRunPage.Learn
                    FirstRunAction.Team -> commit(WelcomeAction.Support)
                    FirstRunAction.SignIn -> page = FirstRunPage.SignIn
                    FirstRunAction.Retry -> appState.startFirstRunSetup()
                }
            }
        FirstRunPage.Learn ->
            LearnWhiteNoiseScreen(
                onBack = { page = FirstRunPage.Chats },
                onShareProfile = null,
            )
        FirstRunPage.Settings -> FirstRunSettings(appState, onBack = { page = FirstRunPage.Chats })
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

/** Show which action will resume if the user retries account creation. */
@StringRes
private fun FirstRunChats.retryDestination(): Int? =
    when {
        pendingProfile != null -> R.string.chat_list_search_open_profile
        pendingAction == WelcomeAction.Support.name -> R.string.first_run_say_hi_team
        pendingAction == WelcomeAction.ShareProfile.name -> R.string.first_run_share_contact
        pendingAction == WelcomeAction.Search.name -> R.string.first_run_search_by_name
        else -> null
    }

/**
 * First launch offers an editable name, contact actions and sign-in. Account creation replaces the choices
 * with progress. After a failure, Retry, Sign in and Settings remain available.
 */
@Composable
@Suppress("FunctionNaming", "LongParameterList")
internal fun FirstRunChatsContent(
    nickname: String,
    connecting: Boolean,
    failed: Boolean,
    suggestName: (String?) -> String,
    onRename: (String) -> Unit,
    onSettings: () -> Unit,
    @StringRes retryDestination: Int? = null,
    onAction: (FirstRunAction) -> Unit,
) {
    var renaming by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.white_noise)
    WhiteNoiseScaffold(modifier = Modifier.fillMaxSize().semantics { paneTitle = title }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            // Align the 48 dp Settings target with the leading icons in the action groups.
            val gearInset = WhiteNoiseSpacing.CompactScreenMargin + Dimens.spaceXs
            Box(
                Modifier
                    .widthIn(max = WhiteNoiseSizes.StatePageMaxWidth)
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .padding(horizontal = gearInset),
            ) {
                if (!connecting) {
                    IconButton(
                        onClick = onSettings,
                        modifier = Modifier.align(Alignment.CenterStart).testTag("first_run.settings"),
                    ) {
                        Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.open_settings))
                    }
                }
            }
            val compact = LocalDensity.current.fontScale >= 1.5f || LocalConfiguration.current.screenHeightDp < 600
            val spacing = if (compact) WhiteNoiseSpacing.Related else WhiteNoiseSpacing.Section
            val groupGap = if (compact) WhiteNoiseSpacing.Related else WhiteNoiseSpacing.FormField
            Column(
                modifier =
                    Modifier
                        .widthIn(max = WhiteNoiseSizes.StatePageMaxWidth)
                        .fillMaxSize()
                        .whiteNoiseVerticalScroll(rememberScrollState())
                        .padding(vertical = spacing),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (compact) groupGap else spacing, Alignment.CenterVertically),
            ) {
                FirstRunGreeting(nickname, failed, connecting, compact) { renaming = true }
                if (connecting) {
                    FirstRunProgress()
                } else {
                    FirstRunChoices(failed, retryDestination, groupGap, onAction)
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

/** Keep finding and sharing together, above help and existing-account access. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunChoices(
    failed: Boolean,
    @StringRes retryDestination: Int?,
    groupGap: Dp,
    onAction: (FirstRunAction) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(groupGap)) {
        if (failed) {
            SettingsGroup {
                row("retry") { context ->
                    SettingsAction(
                        context,
                        stringResource(FirstRunAction.Retry.title),
                        onClick = { onAction(FirstRunAction.Retry) },
                        subtitle = retryDestination?.let { stringResource(it) },
                        modifier = Modifier.testTag("first_run.retry"),
                        leading = { SettingsLeadingIcon(FirstRunAction.Retry.icon) },
                    )
                }
            }
        } else {
            FirstRunLinks(listOf(FirstRunAction.Find, FirstRunAction.Share), onAction)
            FirstRunLinks(listOf(FirstRunAction.Learn, FirstRunAction.Team), onAction)
        }
        FirstRunLinks(listOf(FirstRunAction.SignIn), onAction)
    }
}

/** Keep row labels, icons and focus order consistent across first launch and retry. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunLinks(
    choices: List<FirstRunAction>,
    onAction: (FirstRunAction) -> Unit,
) {
    SettingsGroup {
        choices.forEach { action ->
            row(action.name) { context ->
                SettingsLink(
                    context,
                    stringResource(action.title),
                    onClick = { onAction(action) },
                    modifier = Modifier.testTag("first_run.${action.name.lowercase()}"),
                    leading = { SettingsLeadingIcon(action.icon) },
                )
            }
        }
    }
}

/** The White Noise mark and suggested name appear before the user creates or imports an account. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunGreeting(
    nickname: String,
    failed: Boolean,
    connecting: Boolean,
    compact: Boolean,
    onChangeName: () -> Unit,
) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        val size =
            if (compact) Modifier.size(48.dp, 37.dp) else Modifier.size(FIRST_RUN_MARK_WIDTH, FIRST_RUN_MARK_HEIGHT)
        Icon(
            painterResource(R.drawable.ic_white_noise_mark),
            contentDescription = null,
            modifier = size.testTag("first_run.brand"),
        )
        FirstRunName(nickname, editable = !failed && !connecting, onChangeName = onChangeName)
        if (!connecting) {
            Text(
                stringResource(if (failed) R.string.first_run_account_failed else R.string.first_run_instant_setup),
                modifier = if (failed) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier,
                textAlign = TextAlign.Center,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyLarge.copy(lineBreak = LineBreak.Heading),
            )
        }
    }
}

/** The greeting and pencil form one edit target. During setup, show just the chosen name. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunName(
    nickname: String,
    editable: Boolean,
    onChangeName: () -> Unit,
) {
    val edit =
        if (editable) {
            Modifier
                .testTag("first_run.change_name")
                .clip(MaterialTheme.shapes.small)
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.first_run_change_name),
                    onClick = onChangeName,
                ).padding(horizontal = WhiteNoiseSpacing.Related)
        } else {
            Modifier
        }
    Row(
        modifier = edit.heightIn(min = 48.dp).padding(vertical = Dimens.spaceXs).semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        Text(
            if (editable) stringResource(R.string.first_run_greeting, nickname) else nickname,
            modifier = Modifier.weight(1f, fill = false),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.headlineSmall.copy(lineBreak = LineBreak.Heading),
        )
        if (editable) {
            Icon(
                painterResource(R.drawable.ic_edit),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/** Shown in place of the choices while the account is being created. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunProgress() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        CircularProgressIndicator()
        Text(
            stringResource(R.string.first_run_setting_up),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/** Saves a new name on this device without creating an account. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunRenameDialog(
    nickname: String,
    suggestName: (String?) -> String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val name: TextFieldState = rememberTextFieldState(nickname, TextRange(0, nickname.length))
    var suggestion by remember { mutableStateOf<String?>(null) }
    // A user edit retires the announcement even if they later type the same name.
    LaunchedEffect(name.text) {
        if (suggestion != name.text.toString()) suggestion = null
    }

    // Save only a changed name. Cancel keeps the previous suggestion.
    fun changedName() = ProfileSanitizer.displayName(name.text.toString())?.takeIf { it != nickname }
    WhiteNoiseAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.first_run_change_name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField)) {
                Text(stringResource(R.string.first_run_change_name_detail))
                val focus = remember { FocusRequester() }
                LaunchedEffect(focus) { focus.requestFocus() }
                WhiteNoiseTextField(
                    state = name,
                    modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("first_run.name"),
                    label = { Text(stringResource(R.string.name)) },
                    trailingIcon = {
                        RandomProfileNameButton(
                            enabled = true,
                            onClick = {
                                val next = suggestName(name.text.toString())
                                name.setTextAndPlaceCursorAtEnd(next)
                                suggestion = next
                            },
                            modifier =
                                Modifier.semantics {
                                    liveRegion = LiveRegionMode.Polite
                                    suggestion?.takeIf { it == name.text.toString() }?.let { stateDescription = it }
                                },
                        )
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

private val FIRST_RUN_MARK_WIDTH = 96.dp
private val FIRST_RUN_MARK_HEIGHT = 74.dp
