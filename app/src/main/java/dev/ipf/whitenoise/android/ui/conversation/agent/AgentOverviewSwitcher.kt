@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.EmojiLabel
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseFilterChip
import dev.ipf.whitenoise.android.ui.common.rememberSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.emojiPlainText
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.flow.first

@Immutable
private data class AgentOverviewChip(
    val pubkeyHex: String,
    val label: String,
    val entry: AgentSelectorEntry,
)

/** Compact horizontal chip switcher shown in the agents' overview when several agents share the chat. */
@Composable
@Suppress("LongParameterList")
internal fun AgentOverviewSwitcher(
    overviews: List<AgentOverview>,
    selectedHex: String?,
    nameOf: (String) -> String,
    pictureOf: (String) -> String?,
    onSelect: (String) -> Unit,
    unavailableAgentHex: String? = null,
    allowRemoteAvatarFetchOf: (String) -> Boolean = { true },
    storedPictureOf: (String) -> ImageBitmap? = { null },
) {
    val chips =
        buildOverviewChips(overviews, unavailableAgentHex, nameOf, pictureOf, allowRemoteAvatarFetchOf).map { chip ->
            chip.copy(entry = chip.entry.copy(picture = storedPictureOf(chip.pubkeyHex)))
        }
    val selectedIndex = chips.indexOfFirst { it.pubkeyHex.equals(selectedHex, ignoreCase = true) }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = selectedIndex.coerceAtLeast(0))
    val animationsEnabled = rememberSystemAnimationsEnabled()
    var initialized by remember { mutableStateOf(false) }
    val chipKeys = chips.map { it.pubkeyHex }
    LaunchedEffect(selectedHex, selectedIndex, chipKeys) {
        if (selectedIndex in chips.indices) {
            listState.revealSelectedChip(
                index = selectedIndex,
                key = chips[selectedIndex].pubkeyHex,
                animate = animationsEnabled && initialized,
            )
        }
        initialized = true
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val usableWidth = (maxWidth - WhiteNoiseSpacing.SettingsSectionInset * 2).coerceAtLeast(0.dp)
        LazyRow(
            state = listState,
            modifier = Modifier.fillMaxWidth().testTag(AGENT_OVERVIEW_SWITCHER_TAG),
            contentPadding = PaddingValues(horizontal = WhiteNoiseSpacing.SettingsSectionInset),
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        ) {
            items(chips, key = { it.pubkeyHex }) { chip ->
                val spokenLabel = emojiPlainText(chip.label)
                WhiteNoiseFilterChip(
                    selected = chip.pubkeyHex.equals(selectedHex, ignoreCase = true),
                    onClick = { onSelect(chip.pubkeyHex) },
                    modifier =
                        Modifier
                            .widthIn(max = usableWidth)
                            .testTag("$AGENT_OVERVIEW_CHIP_TAG_PREFIX.${chip.pubkeyHex}"),
                    showCheck = false,
                    contentDescription = spokenLabel,
                    label = {
                        EmojiLabel(
                            text = chip.label,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    leadingIcon = {
                        AgentLabAvatar(chip.entry, AgentSwitcherAvatarSize, Modifier.size(AgentSwitcherAvatarSize))
                    },
                )
            }
        }
    }
}

private fun buildOverviewChips(
    overviews: List<AgentOverview>,
    unavailableAgentHex: String?,
    nameOf: (String) -> String,
    pictureOf: (String) -> String?,
    allowRemoteAvatarFetchOf: (String) -> Boolean,
): List<AgentOverviewChip> =
    buildList {
        overviews.forEach { overview ->
            val hex = overview.agentPubkeyHex
            val name = nameOf(hex)
            val chipLabel =
                overview.body.label
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "$name · $it" }
                    ?: name
            add(
                AgentOverviewChip(
                    pubkeyHex = hex,
                    label = chipLabel,
                    entry =
                        AgentSelectorEntry(
                            pubkeyHex = hex,
                            name = name,
                            pictureUrl = pictureOf(hex),
                            status = overview.status,
                            lab = agentLabFor(overview.session.harness, overview.body.settings),
                            settings = emptyList(),
                            allowRemoteAvatarFetch = allowRemoteAvatarFetchOf(hex),
                        ),
                ),
            )
        }
        if (unavailableAgentHex != null &&
            none { it.pubkeyHex.equals(unavailableAgentHex, ignoreCase = true) }
        ) {
            add(unavailableOverviewChip(unavailableAgentHex, nameOf, pictureOf, allowRemoteAvatarFetchOf))
        }
    }

private fun unavailableOverviewChip(
    pubkeyHex: String,
    nameOf: (String) -> String,
    pictureOf: (String) -> String?,
    allowRemoteAvatarFetchOf: (String) -> Boolean,
): AgentOverviewChip {
    val name = nameOf(pubkeyHex)
    return AgentOverviewChip(
        pubkeyHex = pubkeyHex,
        label = name,
        entry =
            AgentSelectorEntry(
                pubkeyHex = pubkeyHex,
                name = name,
                pictureUrl = pictureOf(pubkeyHex),
                status = null,
                lab = null,
                settings = emptyList(),
                allowRemoteAvatarFetch = allowRemoteAvatarFetchOf(pubkeyHex),
            ),
    )
}

/** Keeps an already-visible selected chip in place and scrolls offscreen or clipped chips cleanly into view. */
private suspend fun LazyListState.revealSelectedChip(
    index: Int,
    key: String,
    animate: Boolean,
) {
    var layout = snapshotFlow { layoutInfo }.first { it.visibleItemsInfo.isNotEmpty() }
    var chip = layout.visibleItemsInfo.firstOrNull { it.index == index && it.key == key }
    val revealAtEnd = chip == null && index >= layout.visibleItemsInfo.first().index
    if (chip == null) {
        scrollToItem(index)
        layout = layoutInfo
        chip = layout.visibleItemsInfo.firstOrNull { it.index == index && it.key == key } ?: return
    }
    val leadingOffset = chip.offset
    val usableEnd = layout.viewportEndOffset - layout.afterContentPadding
    val trailingOverflow = chip.offset + chip.size - usableEnd
    val delta =
        when {
            leadingOffset < 0 -> leadingOffset
            trailingOverflow > 0 || revealAtEnd -> minOf(leadingOffset, trailingOverflow)
            else -> 0
        }
    if (delta != 0) {
        if (animate) animateScrollBy(delta.toFloat()) else scrollBy(delta.toFloat())
    }
}

internal const val AGENT_OVERVIEW_SWITCHER_TAG = "agent.overview.switcher"
internal const val AGENT_OVERVIEW_CHIP_TAG_PREFIX = "agent.overview.chip"
private val AgentSwitcherAvatarSize = 18.dp
