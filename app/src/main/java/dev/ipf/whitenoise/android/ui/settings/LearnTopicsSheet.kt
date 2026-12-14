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
import androidx.compose.ui.semantics.heading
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

internal fun learnTopicRowTag(topic: LearnTopic) = "learn.topic.${topic.name}"

/**
 * Every topic grouped by chapter, opened at the reader's chapter. Choosing a topic jumps there; the tour
 * continues in order from it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming", "LongMethod")
@Composable
internal fun LearnTopicsSheet(
    topics: List<LearnTopic>,
    current: LearnTopic,
    seen: Set<LearnTopic>,
    onDismiss: () -> Unit,
    onSelect: (LearnTopic) -> Unit,
) {
    val chapters = topics.groupBy { it.chapter }
    // Each chapter is a header followed by its topics, so the current chapter's header is its first row.
    val chapterStart =
        chapters.keys
            .takeWhile { it != current.chapter }
            .sumOf { chapters.getValue(it).size + 1 }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = chapterStart)
    val seenLabel = stringResource(R.string.learn_topic_seen)
    val currentLabel = stringResource(R.string.learn_topic_current)
    WhiteNoiseModalBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.testTag(LEARN_TOPICS_SHEET_TAG)) {
        WhiteNoiseSheetHeader(title = stringResource(R.string.learn_all_topics), onClose = onDismiss)
        WhiteNoiseLazyColumn(state = list, modifier = Modifier.fillMaxWidth().testTag(LEARN_TOPICS_LIST_TAG)) {
            chapters.forEach { (chapter, chapterTopics) ->
                item(key = chapter.name) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(chapter.title),
                            modifier = Modifier.weight(1f).semantics { heading() },
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            stringResource(
                                R.string.learn_chapter_seen,
                                chapterTopics.count { it in seen },
                                chapterTopics.size,
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                items(chapterTopics, key = { it.name }) { topic ->
                    val isCurrent = topic == current
                    val isSeen = topic in seen
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable { onSelect(topic) }
                            .semantics {
                                selected = isCurrent
                                if (isCurrent) {
                                    stateDescription = currentLabel
                                } else if (isSeen) {
                                    stateDescription = seenLabel
                                }
                            }.testTag(learnTopicRowTag(topic))
                            .padding(horizontal = 24.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        val colors = MaterialTheme.colorScheme
                        val tint = if (isCurrent) colors.primary else colors.onSurfaceVariant
                        Icon(painterResource(topic.icon), contentDescription = null, tint = tint)
                        Text(
                            stringResource(topic.title),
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
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}
