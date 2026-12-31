package dev.ipf.whitenoise.android.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import dev.ipf.whitenoise.android.state.MyAgents
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.myAgentsStore
import dev.ipf.whitenoise.android.state.settingOwner
import dev.ipf.whitenoise.android.ui.theme.amoledSurfaceBorderStroke
import dev.ipf.whitenoise.android.ui.theme.isAmoledSurfaceTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val MY_AGENT_BADGE_TEST_TAG = "my-agent-badge"

/**
 * The agents the user marked as their own: those of the active account, or in an open conversation those of
 * [its account][conversationAgentMarks]. Only what is drawn may depend on it.
 */
internal val LocalMyAgents = compositionLocalOf { MyAgents.None }

/** Whether the user marked [accountId] as their own agent. */
@Composable
internal fun isMyAgent(accountId: String?): Boolean = LocalMyAgents.current.contains(accountId)

/** Whether [accountId] gets a badge: this device knows it as an agent, or the user marked it as their own. */
@Composable
internal fun showsAgentBadge(accountId: String?): Boolean = isMyAgent(accountId) || isKnownAgentAccount(accountId)

/** What a screen reader says for [accountId]'s badge. */
@Composable
internal fun agentBadgeDescription(accountId: String?): String =
    stringResource(
        if (isMyAgent(accountId)) R.string.my_agent_badge_description else R.string.agent_account_badge_description,
    )

/**
 * Follows the marks of [accountRef]. They are read off the main thread and change as soon as the user marks one.
 * [known] is what they are taken for until the first read.
 */
@Composable
internal fun rememberMyAgents(
    appState: WhiteNoiseAppState,
    accountRef: String? = appState.activeAccountRef,
    known: MyAgents = MyAgents.None,
): MyAgents {
    val owner = appState.settingOwner(accountRef)
    var snapshot by remember(owner) { mutableStateOf(known) }
    LaunchedEffect(owner, appState) {
        val store = withContext(Dispatchers.IO) { appState.myAgentsStore }
        store.revision.collect {
            snapshot = withContext(Dispatchers.IO) { store.snapshot(owner) }
        }
    }
    return snapshot
}

/** The badge of an agent account: [MyAgentBadge] for one the user marked, the neutral [AgentAccountBadge] otherwise. */
@Composable
internal fun AgentIdentityBadge(
    accountId: String?,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    if (isMyAgent(accountId)) {
        MyAgentBadge(modifier, compact)
    } else {
        AgentAccountBadge(modifier, compact)
    }
}

/**
 * The badge of an agent the user marked as their own, at the sizes of [AgentAccountBadge]. A square tag with a robot
 * sets it apart from the round sparkle without relying on colour. It is solid, or black with a white outline on AMOLED.
 */
@Composable
internal fun MyAgentBadge(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val amoled = isAmoledSurfaceTheme()
    val description = stringResource(R.string.my_agent_badge_description)
    val scale = LocalDensity.current.fontScale.coerceIn(1f, MAX_BADGE_FONT_SCALE)
    Surface(
        modifier =
            modifier
                .testTag(MY_AGENT_BADGE_TEST_TAG)
                .clearAndSetSemantics { contentDescription = description },
        shape = RoundedCornerShape(BADGE_CORNER),
        color = if (amoled) scheme.surface else scheme.primary,
        contentColor = if (amoled) scheme.onSurface else scheme.onPrimary,
        border = amoledSurfaceBorderStroke(),
    ) {
        if (compact) {
            Box(Modifier.size(COMPACT_BADGE_BASE_SIZE * scale), contentAlignment = Alignment.Center) {
                MyAgentGlyph(scale)
            }
        } else {
            Row(
                modifier = Modifier.padding(horizontal = TAG_HORIZONTAL_PADDING, vertical = TAG_VERTICAL_PADDING),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(TAG_CONTENT_GAP),
            ) {
                MyAgentGlyph(scale)
                Text(
                    text = stringResource(R.string.my_agent_badge_label),
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

/** The robot glyph, which tells this badge from the agent badge without colour. */
@Composable
private fun MyAgentGlyph(scale: Float) {
    Icon(
        painter = painterResource(R.drawable.ic_robot),
        contentDescription = null,
        modifier = Modifier.size(BADGE_ICON_BASE_SIZE * scale),
    )
}

private const val MAX_BADGE_FONT_SCALE = 1.5f
private val BADGE_CORNER = 4.dp
private val BADGE_ICON_BASE_SIZE = 13.dp
private val COMPACT_BADGE_BASE_SIZE = 18.dp
private val TAG_HORIZONTAL_PADDING = 5.dp
private val TAG_VERTICAL_PADDING = 2.dp
private val TAG_CONTENT_GAP = 3.dp
