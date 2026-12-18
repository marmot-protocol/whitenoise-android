@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.common.Avatar

/**
 * Draws a provider mark on the caller's surface. Agents with an unknown or shared lab keep
 * their round contact avatar so they remain distinguishable. Callers supply the accessible name.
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
                pictureUrl = entry.pictureUrl,
                pictureDomain = AvatarImageLoader.publicProfiles(),
                allowRemoteFetch = entry.allowRemoteAvatarFetch,
                monogramOverride = fallbackMark?.monogram,
                paletteIndexOverride = fallbackMark?.paletteIndex,
            )
        }
        return
    }
    val mark = modifier.size(size)
    if (lab == AgentLab.OpenAi || lab == AgentLab.Antigravity) {
        Icon(painterResource(lab.markRes), null, mark, tint = MaterialTheme.colorScheme.onSurface)
    } else {
        Image(painterResource(lab.markRes), null, mark)
    }
}

@get:DrawableRes
private val AgentLab.markRes: Int
    get() =
        when (this) {
            AgentLab.OpenAi -> R.drawable.ic_agent_lab_openai
            AgentLab.Anthropic -> R.drawable.ic_agent_lab_claude
            AgentLab.Google -> R.drawable.ic_agent_lab_gemini
            AgentLab.Antigravity -> R.drawable.ic_harness_antigravity
        }
