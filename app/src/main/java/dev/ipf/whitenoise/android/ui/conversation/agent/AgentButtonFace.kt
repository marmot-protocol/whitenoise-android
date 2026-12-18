@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerShortcutIconSize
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
 * the shared mark. A working target has priority behind it, followed by a held rear agent unless it has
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
 * Each mark breathes with its own agent. The rear mark peeks out above the front one, with a small
 * cut-out that mirrors in RTL. Targeting alone leaves the sizes, alignment and cut-out unchanged.
 */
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
    }
}

internal const val AGENT_SELECTOR_ALSO_WORKING_TAG = "composer.agent.also"

/** Matches the breath's own hold, so a turn that ends and another that starts moments later keep one face. */
private const val AGENT_FACE_HOLD_MILLIS = 1500L
private val AgentFaceArea = 40.dp
private val AgentFaceSize = 28.dp
private val StackedFrontSize = 24.dp
private val StackedBackSize = 22.dp
private val StackedBackInset = 1.dp
private val StackGap = 2.dp
private val StackedFrontInset = 3.dp
