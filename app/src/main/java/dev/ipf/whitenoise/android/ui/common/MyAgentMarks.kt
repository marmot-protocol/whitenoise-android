package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.NPUB_PREFIX
import dev.ipf.whitenoise.android.state.MyAgents
import dev.ipf.whitenoise.android.state.SettingOwner
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.myAgentsStore
import dev.ipf.whitenoise.android.state.resolveNpubForDisplay
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.ui.settings.FullPublicKey
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Changes the marks of one account. A mark is only this user's private note; it is never sent and grants nothing. */
internal interface MyAgentMarks {
    /** The complete public key to compare, or null while it cannot be shown. */
    suspend fun publicKey(accountIdHex: String): String?

    /** Adds or removes the user's mark. */
    fun set(
        accountIdHex: String,
        mine: Boolean,
    )
}

/** The active account's marks, or null where nothing can be marked. */
internal val LocalMyAgentMarks = compositionLocalOf<MyAgentMarks?> { null }

/**
 * Marks for the active account. After an account switch the earlier ones change nothing anymore, and neither do they
 * once another account has taken over the same label.
 */
@Composable
internal fun rememberMyAgentMarks(appState: WhiteNoiseAppState): MyAgentMarks? {
    val owner = appState.settingOwner()
    return remember(appState, owner) { owner?.let { AccountMyAgentMarks(appState, it) } }
}

/**
 * The marks inside an open conversation of [accountRef]. A notification can open it before its account is active, and
 * until then the badges of the account being left must not show in it, nor can an agent be marked.
 */
@Composable
internal fun conversationAgentMarks(
    appState: WhiteNoiseAppState,
    accountRef: String,
): Array<ProvidedValue<*>> {
    val active = appState.settingOwner(accountRef) == appState.settingOwner()
    val known = if (active) LocalMyAgents.current else MyAgents.None
    return arrayOf(
        LocalMyAgents provides rememberMyAgents(appState, accountRef, known),
        LocalMyAgentMarks provides LocalMyAgentMarks.current.takeIf { active },
    )
}

private class AccountMyAgentMarks(
    private val appState: WhiteNoiseAppState,
    private val owner: SettingOwner,
) : MyAgentMarks {
    private val current: Boolean
        get() = appState.settingOwner() == owner && !appState.signOutInProgress && !appState.wipeInProgress

    /** Never returns the hex fallback, which the user could not compare. */
    override suspend fun publicKey(accountIdHex: String): String? {
        val key = appState.resolveNpubForDisplay(accountIdHex)
        return key.takeIf { it.startsWith(NPUB_PREFIX) }
    }

    /**
     * Runs outside the screen, so leaving right after the tap does not lose it. Removing an account holds the same lock
     * until its marks are gone, so a change that waited for that finds the account gone and cannot bring a mark back.
     */
    override fun set(
        accountIdHex: String,
        mine: Boolean,
    ) = appState.launchMutation {
        val saved =
            appState.withAccountLifetime {
                withContext(Dispatchers.IO) {
                    !current || appState.myAgentsStore.setMine(owner, accountIdHex, mine)
                }
            }
        if (!saved && current) {
            appState.presentTransient(R.string.scoped_setting_save_failed, kind = TransientNoticeKind.Information)
        }
    }
}

/**
 * The switch that marks [agentIdHex] as the user's own agent. Marking first asks to compare the full key, unless the
 * screen already shows it to be compared ([keyShown]). Nothing the agent says about itself reaches this choice.
 */
@Composable
internal fun MyAgentMarkSwitch(
    agentIdHex: String,
    modifier: Modifier = Modifier,
    keyShown: Boolean = false,
) {
    val marks = LocalMyAgentMarks.current ?: return
    var confirming by remember(marks, agentIdHex) { mutableStateOf(false) }
    val mine = isMyAgent(agentIdHex)
    SettingsGroup(modifier = modifier) {
        switchRow(
            key = "my_agent",
            titleRes = R.string.my_agent_badge_label,
            checked = mine,
            onCheckedChange = { on -> if (on && !keyShown) confirming = true else marks.set(agentIdHex, on) },
            iconRes = R.drawable.ic_robot,
            subtitleRes = R.string.my_agent_private,
            modifier = Modifier.testTag(MY_AGENT_SWITCH_TEST_TAG),
        )
    }
    if (confirming) {
        MyAgentConfirmDialog(
            agentIdHex = agentIdHex,
            marks = marks,
            onDismiss = { confirming = false },
        )
    }
}

/** Shows the agent's full key and marks it only once the user says that it matches. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MyAgentConfirmDialog(
    agentIdHex: String,
    marks: MyAgentMarks,
    onDismiss: () -> Unit,
) {
    var attempt by remember(marks, agentIdHex) { mutableIntStateOf(0) }
    var npub by remember(marks, agentIdHex) { mutableStateOf<String?>(null) }
    var failed by remember(marks, agentIdHex) { mutableStateOf(false) }
    LaunchedEffect(marks, agentIdHex, attempt) {
        failed = false
        npub = marks.publicKey(agentIdHex)
        failed = npub == null
    }
    ConfirmDialog(
        title = stringResource(R.string.my_agent_confirm_title),
        message = stringResource(R.string.my_agent_confirm_message),
        confirmLabel = stringResource(R.string.my_agent_confirm_action),
        onConfirm = {
            marks.set(agentIdHex, mine = true)
            onDismiss()
        },
        onDismiss = onDismiss,
        identity = {
            val key = npub
            when {
                key != null -> FullPublicKey(key, Modifier.fillMaxWidth(), testTag = MY_AGENT_KEY_TEST_TAG)
                failed -> {
                    Text(stringResource(R.string.media_unavailable_short))
                    TextButton(onClick = { attempt++ }, modifier = Modifier.testTag(MY_AGENT_KEY_RETRY_TEST_TAG)) {
                        Text(stringResource(R.string.retry))
                    }
                }
                else -> LoadingIndicator()
            }
        },
        confirmEnabled = npub != null,
        protectInput = true,
        confirmTag = MY_AGENT_CONFIRM_TEST_TAG,
    )
}

/** The mark on a person's profile, offered only for accounts that carry an agent badge. */
@Composable
internal fun ProfileMyAgentMark(accountIdHex: String) {
    if (showsAgentBadge(accountIdHex)) {
        MyAgentMarkSwitch(accountIdHex, Modifier.padding(top = WhiteNoiseSpacing.FormField))
    }
}

internal const val MY_AGENT_SWITCH_TEST_TAG = "my-agent-switch"
internal const val MY_AGENT_KEY_TEST_TAG = "my-agent-key"
internal const val MY_AGENT_KEY_RETRY_TEST_TAG = "my-agent-key-retry"
internal const val MY_AGENT_CONFIRM_TEST_TAG = "my-agent-confirm"
