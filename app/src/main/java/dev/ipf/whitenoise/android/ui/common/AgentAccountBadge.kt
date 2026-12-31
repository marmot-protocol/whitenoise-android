package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.AgentSenderRegistry
import dev.ipf.whitenoise.android.state.KnownAgentAccounts
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.knownAgentAccountsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val AGENT_ACCOUNT_BADGE_TEST_TAG = "agent-account-badge"

internal val LocalKnownAgentAccounts = compositionLocalOf { KnownAgentAccounts.None }

/** Shows [accountId] as an agent in [content], also when the bounded store of observed agents no longer holds it. */
@Composable
internal fun WithKnownAgent(
    accountId: String,
    content: @Composable () -> Unit,
) {
    val known = LocalKnownAgentAccounts.current
    val withAgent = remember(known, accountId) { known.with(setOf(accountId)) }
    CompositionLocalProvider(LocalKnownAgentAccounts provides withAgent, content = content)
}

/** Whether [accountId] is a known AI agent account for the active account. */
@Composable
internal fun isKnownAgentAccount(accountId: String?): Boolean = LocalKnownAgentAccounts.current.contains(accountId)

/**
 * Observes the active account's durable [KnownAgentAccounts] snapshot off the main thread so agent badges
 * load without blocking the first frame, update reactively as new agent activity is seen, and survive restarts.
 */
@Composable
internal fun rememberKnownAgentAccounts(appState: WhiteNoiseAppState): KnownAgentAccounts {
    val accountRef = appState.activeAccountRef
    val ownAccountIdHex = appState.activeAccount?.accountIdHex
    var snapshot by remember(accountRef) { mutableStateOf(KnownAgentAccounts.None) }
    LaunchedEffect(accountRef, ownAccountIdHex, appState) {
        if (accountRef == null) {
            snapshot = KnownAgentAccounts.None
            return@LaunchedEffect
        }
        val store = withContext(Dispatchers.IO) { appState.knownAgentAccountsStore }
        val earlySenders = AgentSenderRegistry.knownSenders(accountRef)
        if (earlySenders.isNotEmpty()) {
            withContext(Dispatchers.IO) { store.rememberAll(accountRef, earlySenders) }
        }
        store.revision.collect {
            snapshot = withContext(Dispatchers.IO) { store.snapshot(accountRef, ownAccountIdHex) }
        }
    }
    return snapshot
}

/**
 * Monochrome Material 3 badge distinguishing AI agent accounts from human contacts and NIP-05 checkmarks.
 *
 * Uses a bordered tonal pill (`compact = false`) with the agent sparkle glyph and short "Agent" label for
 * spacious surfaces (profiles, rosters, invites), or a bordered circular icon badge (`compact = true`) for
 * tight single-line headers (chat rows, conversation headers, message sender lines). TalkBack announces
 * "AI agent" once without duplicating the visual text.
 */
@Composable
internal fun AgentAccountBadge(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val description = stringResource(R.string.agent_account_badge_description)
    val scale = LocalDensity.current.fontScale.coerceIn(1f, MAX_BADGE_FONT_SCALE)
    val iconSize = BADGE_ICON_BASE_SIZE * scale
    Surface(
        modifier =
            modifier
                .testTag(AGENT_ACCOUNT_BADGE_TEST_TAG)
                .clearAndSetSemantics { contentDescription = description },
        shape = CircleShape,
        color = scheme.secondaryContainer,
        contentColor = scheme.onSecondaryContainer,
        border = BorderStroke(1.dp, scheme.outlineVariant),
    ) {
        if (compact) {
            Box(
                modifier = Modifier.size(COMPACT_BADGE_BASE_SIZE * scale),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_ai_agents),
                    contentDescription = null,
                    modifier = Modifier.size(iconSize),
                )
            }
        } else {
            Row(
                modifier = Modifier.padding(horizontal = PILL_HORIZONTAL_PADDING, vertical = PILL_VERTICAL_PADDING),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(PILL_CONTENT_GAP),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_ai_agents),
                    contentDescription = null,
                    modifier = Modifier.size(iconSize),
                )
                Text(
                    text = stringResource(R.string.agent_account_badge_label),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

private const val MAX_BADGE_FONT_SCALE = 1.5f
private val BADGE_ICON_BASE_SIZE = 12.dp
private val COMPACT_BADGE_BASE_SIZE = 18.dp
private val PILL_HORIZONTAL_PADDING = 6.dp
private val PILL_VERTICAL_PADDING = 2.dp
private val PILL_CONTENT_GAP = 3.dp
