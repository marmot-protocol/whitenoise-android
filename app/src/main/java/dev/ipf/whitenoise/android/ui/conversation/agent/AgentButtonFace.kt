@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerShortcutIconSize

/** The addressed agents lead the button. Otherwise another working agent can appear behind the shown one. */
@Immutable
internal data class AgentButtonFace(
    val shown: AgentSelectorEntry?,
    val alsoWorking: List<AgentSelectorEntry>,
    val targets: List<AgentSelectorEntry>,
    val behind: AgentSelectorEntry? = alsoWorking.firstOrNull(),
    val sharedLabs: Set<AgentLab> = emptySet(),
    val fallbackMarks: Map<String, AgentFallbackMark> = emptyMap(),
)

/** Whether [entry] can carry its lab's mark: an agent sharing its lab would look identical, so each gets its own. */
internal fun AgentButtonFace.showsLabMark(entry: AgentSelectorEntry): Boolean = entry.lab !in sharedLabs

/** Fallback monogram/palette overrides when same-lab agents without pictures would otherwise draw identical marks. */
internal fun AgentButtonFace.fallbackMark(entry: AgentSelectorEntry): AgentFallbackMark? = fallbackMarks[entry.pubkeyHex]

/** Holds the order of current workers while the addressed agents take priority over activity. */
internal fun agentButtonFace(
    entries: List<AgentSelectorEntry>,
    held: String? = null,
    heldBehind: String? = null,
    mention: ComposerAgentMention? = null,
): AgentButtonFace {
    val targets =
        if (mention == null) {
            entries.filter { it.targeted }
        } else {
            mention.pubkeyHexes.mapNotNull { hex ->
                entries.firstOrNull { it.pubkeyHex.equals(hex, ignoreCase = true) }
            }
        }
    val working = entries.filter { it.status == AgentStatus.Working }
    val shown =
        targets.firstOrNull()
            ?: working.firstOrNull { it.pubkeyHex == held }
            ?: working.firstOrNull { it.pubkeyHex == heldBehind }
            ?: working.firstOrNull()
            ?: entries.singleOrNull()
    val alsoWorking = working.filter { it.pubkeyHex != shown?.pubkeyHex }
    val behind =
        targets.getOrNull(1) ?: alsoWorking.firstOrNull { it.pubkeyHex == heldBehind } ?: alsoWorking.firstOrNull()
    val sharedLabs =
        entries
            .mapNotNull { it.lab }
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys
    val fallbackMarks = sharedLabFallbackMarks(entries, sharedLabs)
    return AgentButtonFace(shown, alsoWorking, targets, behind, sharedLabs, fallbackMarks)
}

/** Keeps current workers in order without leaving a finished worker on the button. */
@Composable
internal fun rememberAgentButtonFace(
    entries: List<AgentSelectorEntry>,
    mention: ComposerAgentMention?,
): AgentButtonFace {
    var held by remember { mutableStateOf<String?>(null) }
    var heldBehind by remember { mutableStateOf<String?>(null) }
    val face = agentButtonFace(entries, held, heldBehind, mention)
    SideEffect {
        held = face.shown?.takeIf { it.status == AgentStatus.Working }?.pubkeyHex
        heldBehind = face.behind?.pubkeyHex
    }
    return face
}

/** The front mark carries @ when the next message addresses the shown agents. */
@Composable
internal fun AgentFaceMarks(
    face: AgentButtonFace,
    modifier: Modifier = Modifier,
) {
    val shown = face.shown ?: return
    val behind = face.behind
    val frontSize =
        when {
            behind != null -> StackedFrontSize
            // A lab mark sits in the toolbar's icon box, so it matches the composer's other buttons.
            face.showsLabMark(shown) && shown.lab != null -> ComposerShortcutIconSize
            else -> AgentFaceSize
        }
    Box(modifier.size(AgentFaceArea)) {
        behind?.let { other ->
            val pulse = key(other.pubkeyHex) { rememberAgentBreath(other.status == AgentStatus.Working) }
            Box(
                Modifier
                    .matchParentSize()
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                    .drawWithContent {
                        drawContent()
                        // The front mark's centre, from the measured face so a narrower toolbar slot keeps the cut.
                        val inset = (StackedFrontInset + frontSize / 2).toPx()
                        val x = if (layoutDirection == LayoutDirection.Rtl) inset else size.width - inset
                        val center = Offset(x, size.height - inset)
                        drawCircle(Color.Black, (frontSize / 2 + StackGap).toPx(), center, blendMode = BlendMode.Clear)
                    }.testTag(AGENT_SELECTOR_ALSO_WORKING_TAG),
            ) {
                val place =
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(start = StackedBackInset, top = StackedBackInset)
                        .graphicsLayer { alpha = pulse.value }
                AgentLabAvatar(other, StackedBackSize, place, face.showsLabMark(other), face.fallbackMark(other))
            }
        }
        val pulse = key(shown.pubkeyHex) { rememberAgentBreath(shown.status == AgentStatus.Working) }
        val place =
            if (behind == null) {
                Modifier.align(Alignment.Center)
            } else {
                Modifier.align(Alignment.BottomEnd).padding(end = StackedFrontInset, bottom = StackedFrontInset)
            }
        AgentLabAvatar(
            shown,
            frontSize,
            place.graphicsLayer { alpha = pulse.value },
            face.showsLabMark(shown),
            face.fallbackMark(shown),
        )
        if (face.targets.isNotEmpty()) AgentMentionBadge(Modifier.align(Alignment.BottomEnd))
    }
}

internal const val AGENT_SELECTOR_ALSO_WORKING_TAG = "composer.agent.also"

@Composable
/** Marks the agents that the next message addresses. */
private fun AgentMentionBadge(modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier
            .size(15.dp)
            .background(colors.surface, CircleShape)
            .testTag(AGENT_SELECTOR_MENTION_BADGE_TAG),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(R.drawable.ic_alternate_email),
            contentDescription = null,
            modifier = Modifier.size(12.dp),
            tint = colors.onSurface,
        )
    }
}

internal const val AGENT_SELECTOR_MENTION_BADGE_TAG = "composer.agent.mention"

private val AgentFaceArea = 40.dp
private val AgentFaceSize = 28.dp
private val StackedFrontSize = 24.dp
private val StackedBackSize = 22.dp
private val StackedBackInset = 1.dp
private val StackGap = 2.dp
private val StackedFrontInset = 3.dp
