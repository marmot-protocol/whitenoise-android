@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.ui.common.Avatar

/** How much of the avatar's diameter a lab's mark fills. */
private const val AGENT_LAB_MARK_FRACTION = 0.6f

/**
 * The agent's avatar in the composer: the mark of the lab behind its model on a neutral circle, or the agent's own
 * contact avatar when its model is not one this app recognises, or when [labMark] is off because another agent shares
 * the lab. The marks are decorative; callers name the agent.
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
    Box(
        modifier.size(size).background(MaterialTheme.colorScheme.surfaceContainerHighest, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        val markModifier = Modifier.size(size * AGENT_LAB_MARK_FRACTION)
        if (lab == AgentLab.OpenAi || lab == AgentLab.Antigravity) {
            // These marks are monochrome, so they follow the theme's text colour.
            Icon(painterResource(lab.markRes), null, markModifier, tint = MaterialTheme.colorScheme.onSurface)
        } else {
            Image(painterResource(lab.markRes), null, markModifier)
        }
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
