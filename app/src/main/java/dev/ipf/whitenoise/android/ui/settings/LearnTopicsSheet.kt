package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader

internal const val LEARN_TOPICS_SHEET_TAG = "learn.topicsSheet"
internal const val LEARN_TOPICS_LIST_TAG = "learn.topicsList"

internal fun learnTopicRowTag(screen: LearnScreen) = "learn.topic.${screen.name}"

/**
 * Every tour screen, opened at the reader's screen, which is marked as current; screens already seen are ticked.
 * Choosing a screen jumps there, and the tour continues in order from it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming", "LongMethod")
@Composable
internal fun LearnTopicsSheet(
    current: LearnScreen,
    seen: Set<LearnScreen>,
    onDismiss: () -> Unit,
    onSelect: (LearnScreen) -> Unit,
) {
    val list = rememberLazyListState(initialFirstVisibleItemIndex = current.ordinal)
    val seenLabel = stringResource(R.string.learn_topic_seen)
    val currentLabel = stringResource(R.string.learn_topic_current)
    WhiteNoiseModalBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.testTag(LEARN_TOPICS_SHEET_TAG)) {
        WhiteNoiseSheetHeader(title = stringResource(R.string.learn_all_topics), onClose = onDismiss)
        WhiteNoiseLazyColumn(state = list, modifier = Modifier.fillMaxWidth().testTag(LEARN_TOPICS_LIST_TAG)) {
            items(LearnScreen.entries, key = { it.name }) { screen ->
                val isCurrent = screen == current
                val isSeen = screen in seen
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .clickable { onSelect(screen) }
                        .semantics {
                            selected = isCurrent
                            if (isCurrent) {
                                stateDescription = currentLabel
                            } else if (isSeen) {
                                stateDescription = seenLabel
                            }
                        }.testTag(learnTopicRowTag(screen))
                        .padding(horizontal = 24.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    val colors = MaterialTheme.colorScheme
                    val tint = if (isCurrent) colors.primary else colors.onSurfaceVariant
                    Icon(
                        painterResource(screen.icon),
                        contentDescription = null,
                        modifier = Modifier.size(24.dp),
                        tint = tint,
                    )
                    Text(
                        stringResource(screen.title),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = if (isCurrent) FontWeight.SemiBold else null,
                        color = if (isCurrent) colors.primary else colors.onSurface,
                    )
                    if (isSeen && !isCurrent) {
                        Icon(
                            painterResource(R.drawable.ic_check),
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
