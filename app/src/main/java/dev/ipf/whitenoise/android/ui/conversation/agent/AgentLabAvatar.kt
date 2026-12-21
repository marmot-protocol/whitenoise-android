@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.conversation.messages.senderAvatarPictureUrl

/**
 * Draws a provider mark on the caller's surface. Agents with an unknown or shared lab keep
 * their round contact avatar so they remain distinguishable. Callers supply the accessible name. Marks drawn edge to
 * edge keep a Material icon's margin so they look no larger than the icons beside them.
 */
@Composable
internal fun AgentLabAvatar(
    entry: AgentSelectorEntry,
    size: Dp,
    modifier: Modifier = Modifier,
    labMark: Boolean = true,
    fallbackMark: AgentFallbackMark? = null,
) {
    val lab = entry.lab?.takeIf { labMark }
    if (lab == null) {
        Box(modifier) {
            Avatar(
                title = entry.name,
                seed = entry.pubkeyHex,
                size = size,
                pictureUrl = senderAvatarPictureUrl(entry.pictureUrl, entry.picture),
                picture = entry.picture,
                pictureDomain = AvatarImageLoader.publicProfiles(),
                allowRemoteFetch = entry.allowRemoteAvatarFetch,
                monogramOverride = fallbackMark?.monogram,
                paletteIndexOverride = fallbackMark?.paletteIndex,
            )
        }
        return
    }
    val mark = modifier.size(size).padding(if (lab.isFullBleed) size * FULL_BLEED_INSET else 0.dp)
    if (lab == AgentLab.OpenAi) {
        Icon(painterResource(lab.markRes), null, mark, tint = MaterialTheme.colorScheme.onSurface)
    } else {
        Image(painterResource(lab.markRes), null, mark)
    }
}

// A Material icon draws in the middle 20 of its 24 units.
private const val FULL_BLEED_INSET = 2f / 24f

/** The Claude and OpenAI marks fill their whole viewport; the others carry their own margin. */
private val AgentLab.isFullBleed: Boolean
    get() = this == AgentLab.OpenAi || this == AgentLab.Anthropic

@get:DrawableRes
private val AgentLab.markRes: Int
    get() =
        when (this) {
            AgentLab.OpenAi -> R.drawable.ic_agent_lab_openai
            AgentLab.Anthropic -> R.drawable.ic_agent_lab_claude
            AgentLab.Google -> R.drawable.ic_agent_lab_gemini
        }
