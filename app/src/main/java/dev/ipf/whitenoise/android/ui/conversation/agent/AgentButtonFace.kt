@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * What the collapsed agent button shows. [shown] is the agent whose mark it carries, or null for the shared Agents
 * mark when several agents are idle and none is targeted. [behind] is the smaller mark behind it, [alsoWorking] are
 * the other agents working at the same time, and [target] is the agent the viewer's messages mention, which can
 * differ from [shown] while another agent works. [sharedLabs] are the labs behind more than one agent in the chat.
 */
@Immutable
internal data class AgentButtonFace(
    val shown: AgentSelectorEntry?,
    val alsoWorking: List<AgentSelectorEntry>,
    val target: AgentSelectorEntry?,
    val behind: AgentSelectorEntry? = alsoWorking.firstOrNull(),
    val sharedLabs: Set<AgentLab> = emptySet(),
    val fallbackMarks: Map<String, AgentFallbackMark> = emptyMap(),
)

/** Whether [entry] can carry its lab's mark: an agent sharing its lab would look identical, so each gets its own. */
internal fun AgentButtonFace.showsLabMark(entry: AgentSelectorEntry): Boolean = entry.lab !in sharedLabs

/** Fallback monogram/palette overrides when same-lab agents without pictures would otherwise draw identical marks. */
internal fun AgentButtonFace.fallbackMark(entry: AgentSelectorEntry): AgentFallbackMark? = fallbackMarks[entry.pubkeyHex]

/**
 * Picks the button's face from [entries]. [held] keeps the agent already in front while it works and for a moment
 * after, so the visible choice stays stable; otherwise a working target comes first, then any working agent. With
 * nobody working the button keeps a held rear agent for that moment, then shows the target, then a lone agent, then
 * the shared mark. Behind it goes a working target, so its ring stays visible, then the held rear agent, unless it has
 * paused while another agent works, then any other worker.
 */
internal fun agentButtonFace(
    entries: List<AgentSelectorEntry>,
    held: String? = null,
    heldBehind: String? = null,
): AgentButtonFace {
    fun find(key: String?) = key?.let { entries.firstOrNull { entry -> entry.pubkeyHex == it } }
    val target = entries.firstOrNull { it.targeted }
    val working = entries.filter { it.status == AgentStatus.Working }
    val shown =
        find(held)
            ?: working.firstOrNull { it.targeted }
            ?: working.firstOrNull()
            ?: find(heldBehind)
            ?: target
            ?: entries.singleOrNull()
    val alsoWorking = working.filter { it.pubkeyHex != shown?.pubkeyHex }
    val keptBehind =
        find(heldBehind)?.takeIf { it.pubkeyHex != shown?.pubkeyHex && (it in alsoWorking || alsoWorking.isEmpty()) }
    val behind = alsoWorking.firstOrNull { it.targeted } ?: keptBehind ?: alsoWorking.firstOrNull()
    val sharedLabs =
        entries
            .mapNotNull { it.lab }
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys
    val fallbackMarks = sharedLabFallbackMarks(entries, sharedLabs)
    return AgentButtonFace(shown, alsoWorking, target, behind, sharedLabs, fallbackMarks)
}

/** [agentButtonFace] for [entries], holding each shown mark until its agent stops working and a short moment passes. */
@Composable
internal fun rememberAgentButtonFace(entries: List<AgentSelectorEntry>): AgentButtonFace {
    var held by remember { mutableStateOf<String?>(null) }
    var heldBehind by remember { mutableStateOf<String?>(null) }
    val face = agentButtonFace(entries, held, heldBehind)
    HoldWhileWorking(face.shown) { held = it }
    HoldWhileWorking(face.behind) { heldBehind = it }
    return face
}

/** Holds [entry]'s key while it works, and releases it once it has stopped for [AGENT_FACE_HOLD_MILLIS]. */
@Composable
private fun HoldWhileWorking(
    entry: AgentSelectorEntry?,
    hold: (String?) -> Unit,
) {
    val worker = entry?.takeIf { it.status == AgentStatus.Working }?.pubkeyHex
    LaunchedEffect(worker) {
        if (worker != null) {
            hold(worker)
        } else {
            delay(AGENT_FACE_HOLD_MILLIS)
            hold(null)
        }
    }
}

/**
 * The shown agent's mark, centred where the button always draws it, with a ring in the theme's selected colour on
 * whichever mark is the agent the viewer's messages mention. While other agents work, [AgentButtonFace.behind] peeks
 * out smaller behind it from the top corner, cut away around the front mark, so concurrent work shows without a badge.
 * Each mark breathes from its own agent's state.
 */
@Composable
internal fun AgentFaceMarks(
    face: AgentButtonFace,
    modifier: Modifier = Modifier,
) {
    val shown = face.shown ?: return
    val behind = face.behind
    val selected = face.target?.pubkeyHex == shown.pubkeyHex
    val frontSize = if (behind != null) StackedFrontSize else AgentFaceSize
    val ring = SelectedRingWidth + SelectedRingGap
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
                        val inset = (ring + frontSize / 2).toPx()
                        val x = if (layoutDirection == LayoutDirection.Rtl) inset else size.width - inset
                        val gap = if (selected) ring + StackGap else StackGap
                        val center = Offset(x, size.height - inset)
                        drawCircle(Color.Black, (frontSize / 2 + gap).toPx(), center, blendMode = BlendMode.Clear)
                    }.testTag(AGENT_SELECTOR_ALSO_WORKING_TAG),
            ) {
                if (face.target?.pubkeyHex == other.pubkeyHex) {
                    // Only the avatar breathes, so the ring naming the mentioned agent stays steady.
                    val place = Modifier.align(Alignment.TopStart)
                    RingedMark(face, other, StackedBackSize - SelectedRingWidth, place) { pulse.value }
                } else {
                    val inset = Modifier.padding(start = StackedBackInset, top = StackedBackInset)
                    val breathing = Modifier.graphicsLayer { alpha = pulse.value }
                    val place = Modifier.align(Alignment.TopStart).then(inset).then(breathing)
                    AgentLabAvatar(other, StackedBackSize, place, face.showsLabMark(other), face.fallbackMark(other))
                }
            }
        }
        val pulse = key(shown.pubkeyHex) { rememberAgentBreath(shown.status == AgentStatus.Working) }
        val align = Modifier.align(if (behind != null) Alignment.BottomEnd else Alignment.Center)
        if (selected) {
            RingedMark(face, shown, frontSize, align) { pulse.value }
        } else {
            Box(align.size(frontSize + ring * 2), contentAlignment = Alignment.Center) {
                val breathing = Modifier.graphicsLayer { alpha = pulse.value }
                AgentLabAvatar(shown, frontSize, breathing, face.showsLabMark(shown), face.fallbackMark(shown))
            }
        }
    }
}

/**
 * [entry]'s mark at [size] inside the selected ring, which marks the agent the viewer's messages mention. [alpha] is
 * read at draw time.
 */
@Composable
private fun RingedMark(
    face: AgentButtonFace,
    entry: AgentSelectorEntry,
    size: Dp,
    modifier: Modifier,
    alpha: () -> Float = { 1f },
) {
    Box(
        modifier
            .size(size + (SelectedRingWidth + SelectedRingGap) * 2)
            .border(SelectedRingWidth, MaterialTheme.colorScheme.primary, CircleShape)
            .testTag(AGENT_SELECTOR_SELECTED_TAG),
        contentAlignment = Alignment.Center,
    ) {
        AgentLabAvatar(
            entry,
            size,
            Modifier.graphicsLayer { this.alpha = alpha() },
            face.showsLabMark(entry),
            face.fallbackMark(entry),
        )
    }
}

internal const val AGENT_SELECTOR_SELECTED_TAG = "composer.agent.selected"
internal const val AGENT_SELECTOR_ALSO_WORKING_TAG = "composer.agent.also"

/** Matches the breath's own hold, so a turn that ends and another that starts moments later keep one face. */
private const val AGENT_FACE_HOLD_MILLIS = 1500L
private val AgentFaceArea = 40.dp
private val AgentFaceSize = 28.dp
private val StackedFrontSize = 24.dp
private val StackedBackSize = 22.dp
private val StackedBackInset = 1.dp
private val StackGap = 2.dp
private val SelectedRingWidth = 2.dp
private val SelectedRingGap = 1.dp
