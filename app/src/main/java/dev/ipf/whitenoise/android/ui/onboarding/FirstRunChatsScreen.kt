package dev.ipf.whitenoise.android.ui.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.WelcomeAction
import dev.ipf.whitenoise.android.ui.chats.WelcomeChats
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseScaffold
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBarNavigation
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

private enum class FirstRunPage { Chats, SignIn }

/**
 * A fresh install creates its account with the suggested name the first time Chats appears, with no confirmation and no
 * progress indicator; after that only Retry creates it. Every welcome action is available at once: one tapped before
 * the account exists runs when Chats opens. Only a failed creation shows its error, with Retry and Sign in or restore.
 */
@Composable
@Suppress("FunctionNaming")
internal fun FirstRunChatsScreen(
    appState: WhiteNoiseAppState,
    nickname: String,
) {
    val setup = appState.firstRunChats
    var page by rememberSaveable { mutableStateOf(FirstRunPage.Chats) }
    LaunchedEffect(Unit) { if (setup.takeAutoStart()) appState.startFirstRunSetup() }
    BackHandler(enabled = page != FirstRunPage.Chats) { page = FirstRunPage.Chats }
    when (page) {
        FirstRunPage.Chats ->
            FirstRunChatsContent(nickname = nickname, failed = setup.failed && !setup.connecting) { action ->
                when (action) {
                    WelcomeAction.Retry -> appState.startFirstRunSetup()
                    WelcomeAction.SignIn ->
                        if (setup.connecting) {
                            setup.queue(action.name)
                        } else {
                            setup.declineAutoStart()
                            page = FirstRunPage.SignIn
                        }
                    else -> setup.queue(action.name)
                }
            }
        FirstRunPage.SignIn -> OnboardingScreen(appState, onBackFromSignIn = { page = FirstRunPage.Chats })
    }
}

/** Stateless first-run Chats: the new profile's avatar in the top bar over the welcome page. */
@Composable
@Suppress("FunctionNaming")
internal fun FirstRunChatsContent(
    nickname: String,
    failed: Boolean,
    onAction: (WelcomeAction) -> Unit,
) {
    WhiteNoiseScaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            WhiteNoiseTopBar(
                title = "",
                onBack = {},
                scrollBehavior = null,
                navigation = WhiteNoiseTopBarNavigation.None,
                navigationAccessory = {
                    Box(
                        Modifier.padding(start = WhiteNoiseSpacing.Related).size(FIRST_RUN_AVATAR_TOUCH_TARGET),
                        contentAlignment = Alignment.Center,
                    ) {
                        Avatar(title = nickname, seed = nickname, size = FIRST_RUN_AVATAR_SIZE)
                    }
                },
            )
        },
    ) { padding ->
        WelcomeChats(
            name = nickname,
            onAction = { action, _ -> onAction(action) },
            modifier = Modifier.padding(padding),
            created = true,
            failed = failed,
        )
    }
}

private val FIRST_RUN_AVATAR_SIZE = 40.dp
private val FIRST_RUN_AVATAR_TOUCH_TARGET = 48.dp
