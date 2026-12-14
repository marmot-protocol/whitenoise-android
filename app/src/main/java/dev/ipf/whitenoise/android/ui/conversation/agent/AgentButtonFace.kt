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
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

/**
 * What the collapsed agent button shows. [shown] is the agent whose mark it carries, or null for the shared Agents mark
 * when several agents are idle and none is targeted. [alsoWorking] are the other agents working at the same time, and
 * [target] is the agent the viewer's messages mention, which can differ from [shown] while another agent works.
 */
@Immutable
internal data class AgentButtonFace(
    val shown: AgentSelectorEntry?,
    val alsoWorking: List<AgentSelectorEntry>,
    val target: AgentSelectorEntry?,
)

/**
 * Picks the button's face from [entries]. A working agent comes first so the button names who is working, even when
 * another agent is targeted; [held] keeps the agent the button already shows while it still works, or for a moment
 * after its turn ends, so the face does not jump between agents. With no working agent the button shows the target,
 * then a lone agent, then the shared mark.
 */
internal fun agentButtonFace(
    entries: List<AgentSelectorEntry>,
    held: String? = null,
): AgentButtonFace {
    val target = entries.firstOrNull { it.targeted }
    val working = entries.filter { it.status == AgentStatus.Working }
    val kept = held?.let { key -> entries.firstOrNull { it.pubkeyHex == key } }
    val worker = kept?.takeIf { it in working } ?: working.firstOrNull { it.targeted } ?: working.firstOrNull()
    val shown = worker ?: kept ?: target ?: entries.singleOrNull()
    return AgentButtonFace(shown, working.filter { it.pubkeyHex != shown?.pubkeyHex }, target)
}

/** [agentButtonFace] for [entries], holding the shown worker until it stops working and a short moment has passed. */
@Composable
internal fun rememberAgentButtonFace(entries: List<AgentSelectorEntry>): AgentButtonFace {
    var held by remember { mutableStateOf<String?>(null) }
    val face = agentButtonFace(entries, held)
    val worker = face.shown?.takeIf { it.status == AgentStatus.Working }?.pubkeyHex
    LaunchedEffect(worker) {
        if (worker != null) {
            held = worker
        } else {
            delay(AGENT_FACE_HOLD_MILLIS)
            held = null
        }
    }
    return face
}

/**
 * The shown agent's mark, centred where the button always draws it, with a ring in the theme's selected colour while the
 * viewer's messages mention that agent. When other agents work at the same time, the first of them peeks out smaller
 * behind it from the top corner, cut away around the front mark, so concurrent work shows without a badge. Each mark
 * breathes from its own agent's state.
 */
@Composable
internal fun AgentFaceMarks(
    face: AgentButtonFace,
    modifier: Modifier = Modifier,
) {
    val shown = face.shown ?: return
    val behind = face.alsoWorking.firstOrNull()
    val selected = face.target?.pubkeyHex == shown.pubkeyHex
    val frontSize = if (behind != null) StackedFrontSize else AgentFaceSize
    val ring = SelectedRingWidth + SelectedRingGap
    Box(modifier.size(AgentFaceArea)) {
        behind?.let { other ->
            val pulse = key(other.pubkeyHex) { rememberAgentBreath(true) }
            AgentLabAvatar(
                other,
                StackedBackSize,
                Modifier
                    .align(Alignment.TopStart)
                    .padding(start = StackedBackInset, top = StackedBackInset)
                    .graphicsLayer {
                        alpha = pulse.value
                        compositingStrategy = CompositingStrategy.Offscreen
                    }.drawWithContent {
                        drawContent()
                        // The front mark's centre, from this mark's top-start corner.
                        val reach = (AgentFaceArea - ring - frontSize / 2 - StackedBackInset).toPx()
                        val x = if (layoutDirection == LayoutDirection.Rtl) size.width - reach else reach
                        val gap = if (selected) ring + StackGap else StackGap
                        drawCircle(Color.Black, (frontSize / 2 + gap).toPx(), Offset(x, reach), blendMode = BlendMode.Clear)
                    }.testTag(AGENT_SELECTOR_ALSO_WORKING_TAG),
            )
        }
        val pulse = key(shown.pubkeyHex) { rememberAgentBreath(shown.status == AgentStatus.Working) }
        Box(
            Modifier
                .align(if (behind != null) Alignment.BottomEnd else Alignment.Center)
                .size(frontSize + ring * 2)
                .then(
                    if (selected) {
                        Modifier
                            .border(SelectedRingWidth, MaterialTheme.colorScheme.primary, CircleShape)
                            .testTag(AGENT_SELECTOR_SELECTED_TAG)
                    } else {
                        Modifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            AgentLabAvatar(shown, frontSize, Modifier.graphicsLayer { alpha = pulse.value })
        }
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
