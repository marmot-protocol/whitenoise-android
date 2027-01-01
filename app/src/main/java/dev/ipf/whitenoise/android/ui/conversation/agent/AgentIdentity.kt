@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.pageInputGuard
import dev.ipf.whitenoise.android.ui.conversation.messages.senderAvatarPictureUrl
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** An agent whose session details are not here: its avatar, name, [status] and the [stop] of a turn it works on. */
@Composable
@Suppress("LongParameterList") // Who the agent is, how to load its picture, and what it is doing.
internal fun AgentIdentityRow(
    agentPubkeyHex: String,
    agentName: String,
    agentPictureUrl: String?,
    allowRemoteAvatarFetch: Boolean,
    agentPicture: ImageBitmap?,
    @StringRes status: Int,
    stop: AgentItemActions?,
) {
    AgentIdentityWithStop(
        agentPubkeyHex = agentPubkeyHex,
        status = status,
        stop = stop,
        avatar = {
            Avatar(
                title = agentName,
                seed = agentPubkeyHex,
                size = AgentOverviewAvatarSize,
                pictureUrl = senderAvatarPictureUrl(agentPictureUrl, agentPicture),
                picture = agentPicture,
                pictureDomain = AvatarImageLoader.publicProfiles(),
                allowRemoteFetch = allowRemoteAvatarFetch,
            )
        },
    ) { line ->
        EmojiLabel(text = agentName, style = MaterialTheme.typography.titleMedium)
        Text(
            line,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The [avatar], the agent's [words] and its [stop] in one row. Large text gives Stop its own line under the words. The
 * words get the line that says how the agent is doing: its [status], the turn these details were opened for when the
 * agent works on another too, or how its Stop is going. They have room for any such line from the start, so a new one
 * never moves Stop.
 */
@Composable
internal fun AgentIdentityWithStop(
    agentPubkeyHex: String,
    @StringRes status: Int,
    stop: AgentItemActions?,
    avatar: @Composable () -> Unit,
    words: @Composable ColumnScope.(status: String) -> Unit,
) {
    val lineTurn = currentAgentLineTurn(agentPubkeyHex)
    // The agent's status follows its newest session, and the tapped turn or the one to stop can be of another.
    val worksElsewhere = status == AgentStatus.Idle.label && (stop != null || lineTurn?.running == true)
    val statusText = stringResource(if (worksElsewhere) AgentStatus.Working.label else status)
    val stopText = stop?.stopStatusText()?.let { lineTurn?.named(it) ?: it }
    val line = stopText ?: lineTurn?.statusText() ?: statusText
    val statuses = AgentStatus.entries.map { it.label } + R.string.agent_overview_no_session_status
    val stopTexts = stopStatusTexts()
    val lines = statuses.map { stringResource(it) } + stopTexts + lineTurn?.statusTexts(stopTexts).orEmpty()
    val stopBelow = agentButtonTextIsLarge()
    Column(Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
        ) {
            avatar()
            Column(
                Modifier
                    .weight(1f)
                    .keepingTallest(agentPubkeyHex)
                    .roomForLines(line, lines, MaterialTheme.typography.labelLarge),
            ) { words(line) }
            if (!stopBelow) AgentDetailsStop(stop)
        }
        if (stopBelow) Box(Modifier.align(Alignment.End)) { AgentDetailsStop(stop) }
    }
}

/**
 * Stop with an agent's name in Agent details. Its place is there and inert while the agent has no open turn, so a
 * turn that starts or ends moves none of the rows below under the finger. The agent's status says how a Stop is doing.
 */
@Composable
private fun AgentDetailsStop(stop: AgentItemActions?) {
    if (stop == null) {
        Box(Modifier.pageInputGuard(active = false).alpha(0f)) {
            AgentStopButton(AgentItemActions(agentName = "", enabled = false))
        }
    } else {
        AgentStopButton(stop, saysStopping = false)
    }
}
