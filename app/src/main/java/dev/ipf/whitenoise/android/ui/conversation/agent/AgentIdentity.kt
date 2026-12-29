@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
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
    ) {
        EmojiLabel(text = agentName, style = MaterialTheme.typography.titleMedium)
        Text(
            stop?.stopStatusText() ?: stringResource(status),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The [avatar], the agent's [words] and its [stop] in one row. Large text gives Stop its own line under the words. */
@Composable
internal fun AgentIdentityWithStop(
    agentPubkeyHex: String,
    stop: AgentItemActions?,
    avatar: @Composable () -> Unit,
    words: @Composable ColumnScope.() -> Unit,
) {
    val stopBelow = agentButtonTextIsLarge()
    Column(Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.FormField),
        ) {
            avatar()
            Column(Modifier.weight(1f).keepingTallest(agentPubkeyHex), content = words)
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

/**
 * Keeps the words of the agent [pubkeyHex] at least as tall as they have been while the page is open. Without it a line
 * that got shorter, as when a turn ends after an unanswered Stop, would move the rows above or below it.
 */
@Composable
internal fun Modifier.keepingTallest(pubkeyHex: String): Modifier {
    val density = LocalDensity.current
    val tallest = remember(pubkeyHex, density) { mutableIntStateOf(0) }
    return onSizeChanged { tallest.intValue = maxOf(tallest.intValue, it.height) }
        .heightIn(min = with(density) { tallest.intValue.toDp() })
}
