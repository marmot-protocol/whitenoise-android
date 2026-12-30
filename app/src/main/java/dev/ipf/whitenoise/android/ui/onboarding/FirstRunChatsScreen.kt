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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import dev.ipf.whitenoise.android.state.AgentPromptAction
import dev.ipf.whitenoise.android.state.FirstRunChats
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.randomProfilePseudonym
import dev.ipf.whitenoise.android.state.resolveNostrEntityAccountIdHex
import dev.ipf.whitenoise.android.ui.chats.WelcomeAction
import dev.ipf.whitenoise.android.ui.common.RandomProfileNameButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetInset
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.common.rememberSheetTerminalMotion
import dev.ipf.whitenoise.android.ui.common.whiteNoiseVerticalScroll
import dev.ipf.whitenoise.android.ui.icons.Icons
import dev.ipf.whitenoise.android.ui.icons.filled.Settings
import dev.ipf.whitenoise.android.ui.onboarding.setup.DirectoryDraft
import dev.ipf.whitenoise.android.ui.settings.LearnWhiteNoiseScreen
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

private enum class FirstRunPage { Chats, Find, Agent, Learn, SignIn, Settings }

/** The choices on the first-run page, in reading order. */
internal enum class FirstRunAction(
    @param:StringRes val title: Int,
    @param:DrawableRes val icon: Int,
) {
    Find(R.string.first_run_find_people, R.drawable.ic_search),
    Share(R.string.first_run_share_contact, R.drawable.ic_settings_qr_code_2),
    Group(R.string.new_group, R.drawable.ic_group_add),
    Agent(R.string.first_run_connect_agent, R.drawable.ic_ai_agents),
    Learn(R.string.first_run_quick_tour, R.drawable.ic_help),
    Team(R.string.first_run_say_hi_team, R.drawable.ic_settings_chat_bubble_outline),
    SignIn(R.string.first_run_sign_in_existing, R.drawable.ic_settings_key),
    Retry(R.string.retry, R.drawable.ic_refresh),
}

/**
 * A fresh install opens on its suggested name with nothing created or published. The account is created, and its
 * profile published, only by a committing tap: Share, New group, Chat with the team, opening a pasted or
 * scanned contact or searching by name on the Find page, or copying or sharing the setup prompt on the agent page.
 * Opening Find, Connect your agent, Learn, Settings or Sign in creates nothing.
 */
@Composable
@Suppress("FunctionNaming")
internal fun FirstRunChatsScreen(
    appState: WhiteNoiseAppState,
    nickname: String,
) {
    val setup = appState.firstRunChats
    val directory = rememberDirectoryDraft(appState, setup.directoryRestricted)
    var page by rememberSaveable { mutableStateOf(FirstRunPage.Chats) }
    BackHandler(enabled = page != FirstRunPage.Chats) { page = FirstRunPage.Chats }

    /**
     * Creates the account, then Chats opens [action] or the [profile] contact. A press that arrives after Back has
     * left [from], while its button is still drawn, creates nothing.
     */
    fun commit(
        from: FirstRunPage,
        action: WelcomeAction?,
        profile: String? = null,
        prompt: AgentPromptAction? = null,
    ) {
        if (setup.connecting || page != from) return
        setup.queue(action?.name, profile, prompt)
        page = FirstRunPage.Chats
        appState.startFirstRunSetup(directory.restricted)
    }

    when (page) {
        FirstRunPage.Chats ->
            FirstRunChatsContent(
                directory = directory.takeUnless { appState.profileSignUp.firstRunCreationPending },
                nickname = nickname,
                connecting = setup.connecting,
                failed = setup.failed && !setup.connecting,
                retryDestination = setup.retryDestination(),
                suggestName = appState::randomProfilePseudonym,
                onSettings = { if (!setup.connecting) page = FirstRunPage.Settings },
                onRename = setup::updateNickname,
            ) { action ->
                if (setup.connecting) return@FirstRunChatsContent
                routeFirstRunAction(
                    action,
                    navigate = { page = it },
                    commit = { commit(FirstRunPage.Chats, it) },
                    retry = { appState.startFirstRunSetup(directory.restricted) },
                )
            }
        FirstRunPage.Learn -> LearnWhiteNoiseScreen(onBack = { page = FirstRunPage.Chats })
        FirstRunPage.Settings -> FirstRunSettings(appState, onBack = { page = FirstRunPage.Chats })
        FirstRunPage.Find ->
            FirstRunFindPage(
                resolve = { raw -> firstRunContactSuspend(raw, appState::resolveNostrEntityAccountIdHex) },
                onBack = { page = FirstRunPage.Chats },
                onContact = { contact -> commit(FirstRunPage.Find, null, contact) },
                onSearchByName = { commit(FirstRunPage.Find, WelcomeAction.Search) },
            )
        FirstRunPage.Agent ->
            FirstRunAgentPage(
                onBack = { page = FirstRunPage.Chats },
                onAction = { commit(FirstRunPage.Agent, WelcomeAction.ConnectAgent, prompt = it) },
            )
        FirstRunPage.SignIn ->
            OnboardingScreen(appState, directory = directory, onBackFromSignIn = { page = FirstRunPage.Chats })
    }
}

/** Opens a page, which creates nothing, or commits to a choice that needs an account. */
private fun routeFirstRunAction(
    action: FirstRunAction,
    navigate: (FirstRunPage) -> Unit,
    commit: (WelcomeAction) -> Unit,
    retry: () -> Unit,
) {
    when (action) {
        FirstRunAction.Find -> navigate(FirstRunPage.Find)
        FirstRunAction.Share -> commit(WelcomeAction.ShareProfile)
        FirstRunAction.Group -> commit(WelcomeAction.CreateGroup)
        FirstRunAction.Agent -> navigate(FirstRunPage.Agent)
        FirstRunAction.Learn -> navigate(FirstRunPage.Learn)
        FirstRunAction.Team -> commit(WelcomeAction.Support)
        FirstRunAction.SignIn -> navigate(FirstRunPage.SignIn)
        FirstRunAction.Retry -> retry()
    }
}

/** Show which action will resume if the user retries account creation. */
@StringRes
private fun FirstRunChats.retryDestination(): Int? =
    when {
        pendingProfile != null -> R.string.chat_list_search_open_profile
        pendingAction == WelcomeAction.CreateGroup.name -> R.string.new_group
        pendingAction == WelcomeAction.Support.name -> R.string.first_run_say_hi_team
        pendingAction == WelcomeAction.ShareProfile.name -> R.string.first_run_share_contact
        pendingAction == WelcomeAction.Search.name -> R.string.first_run_search_by_name
        pendingAction == WelcomeAction.ConnectAgent.name -> R.string.first_run_connect_agent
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
    directory: DirectoryDraft? = null,
    @StringRes retryDestination: Int? = null,
    onAction: (FirstRunAction) -> Unit,
) {
    var renaming by rememberSaveable { mutableStateOf(false) }
    val title = stringResource(R.string.white_noise)
    WhiteNoiseScaffold(modifier = Modifier.fillMaxSize().semantics { paneTitle = title }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            val short = isShortFirstRunWindow(padding)
            val compact = LocalDensity.current.fontScale >= 1.5f || short
            val dense = short && fitsDenseRow()
            FirstRunHeader(compact, connecting, onSettings)
            // Use a smaller gap under the greeting so the last row is not cut off in short windows.
            val spacing =
                when {
                    dense -> Dimens.spaceXs
                    compact -> WhiteNoiseSpacing.Related
                    else -> WhiteNoiseSpacing.Section
                }
            val groupGap = if (compact) WhiteNoiseSpacing.Related else WhiteNoiseSpacing.FormField
            Column(
                modifier =
                    Modifier
                        .widthIn(max = WhiteNoiseSizes.StatePageMaxWidth)
                        .fillMaxSize()
                        .whiteNoiseVerticalScroll(rememberScrollState())
                        .padding(vertical = if (compact) 0.dp else spacing),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(spacing, Alignment.CenterVertically),
            ) {
                FirstRunGreeting(nickname, failed, connecting, compact) { renaming = true }
                if (connecting) {
                    FirstRunProgress()
                } else {
                    FirstRunChoices(failed, retryDestination, groupGap, dense, onAction)
                    directory?.Action(enabled = true)
                }
            }
        }
    }
    if (renaming) {
        FirstRunRenameSheet(
            nickname = nickname,
            suggestName = suggestName,
            onDismiss = { renaming = false },
        ) { name ->
            renaming = false
            onRename(name)
        }
    }
}

/** Align the 48 dp Settings target with the leading icons in the action groups. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunHeader(
    compact: Boolean,
    connecting: Boolean,
    onSettings: () -> Unit,
) {
    val gearInset = WhiteNoiseSpacing.CompactScreenMargin + Dimens.spaceXs
    Box(
        Modifier
            .widthIn(max = WhiteNoiseSizes.StatePageMaxWidth)
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(horizontal = gearInset),
    ) {
        if (compact) {
            Icon(
                painterResource(R.drawable.ic_white_noise_mark),
                contentDescription = null,
                modifier = Modifier.align(Alignment.Center).size(48.dp, 37.dp).testTag("first_run.brand"),
            )
        }
        if (!connecting) {
            IconButton(
                onClick = onSettings,
                modifier = Modifier.align(Alignment.CenterStart).testTag("first_run.settings"),
            ) {
                Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.open_settings))
            }
        }
    }
}

/** Keep finding, sharing and connecting together, above help and existing-account access. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunChoices(
    failed: Boolean,
    @StringRes retryDestination: Int?,
    groupGap: Dp,
    dense: Boolean,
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
            FirstRunLinks(
                listOf(FirstRunAction.Find, FirstRunAction.Share, FirstRunAction.Group, FirstRunAction.Agent),
                dense,
                onAction,
            )
            FirstRunLinks(listOf(FirstRunAction.Learn, FirstRunAction.Team), dense, onAction)
        }
        FirstRunLinks(listOf(FirstRunAction.SignIn), dense, onAction)
    }
}

/** Keep row labels, icons and focus order consistent across first launch and retry. Short windows use dense rows. */
@Composable
@Suppress("FunctionNaming")
private fun FirstRunLinks(
    choices: List<FirstRunAction>,
    dense: Boolean,
    onAction: (FirstRunAction) -> Unit,
) {
    SettingsGroup {
        choices.forEach { action ->
            row(action.name) { context ->
                SettingsLink(
                    context,
                    stringResource(action.title),
                    onClick = { onAction(action) },
                    modifier = Modifier.denseRow(dense).testTag("first_run.${action.name.lowercase()}"),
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
        if (!compact) {
            Icon(
                painterResource(R.drawable.ic_white_noise_mark),
                contentDescription = null,
                modifier = Modifier.size(FIRST_RUN_MARK_WIDTH, FIRST_RUN_MARK_HEIGHT).testTag("first_run.brand"),
            )
        }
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
        modifier =
            edit
                .heightIn(min = 48.dp)
                .padding(vertical = Dimens.spaceXs)
                .semantics(mergeDescendants = true) { heading() },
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
        modifier = Modifier.padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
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
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("FunctionNaming")
private fun FirstRunRenameSheet(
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

    // Save only a changed name. Closing the sheet keeps the previous suggestion.
    fun changedName() = ProfileSanitizer.displayName(name.text.toString())?.takeIf { it != nickname }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val terminal = rememberSheetTerminalMotion(sheet, nickname)
    val close = { terminal.close(onDismiss) }

    fun save() {
        val value = changedName() ?: return
        terminal.close { onSave(value) }
    }
    WhiteNoiseModalBottomSheet(
        onDismissRequest = close,
        sheetState = sheet,
        interactionEnabled = terminal.acceptsInput,
    ) {
        WhiteNoiseSheetHeader(stringResource(R.string.first_run_change_name), onClose = close)
        Column(
            Modifier
                .fillMaxWidth()
                .whiteNoiseVerticalScroll(rememberScrollState())
                .padding(horizontal = WhiteNoiseSheetInset)
                .padding(bottom = WhiteNoiseSpacing.Section),
            verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
        ) {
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
                onKeyboardAction = { save() },
                lineLimits = TextFieldLineLimits.SingleLine,
            )
            WhiteNoiseButton(
                onClick = ::save,
                enabled = terminal.acceptsInput && changedName() != null,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(stringResource(R.string.save)) }
        }
    }
}

private val FIRST_RUN_MARK_WIDTH = 96.dp
private val FIRST_RUN_MARK_HEIGHT = 74.dp
