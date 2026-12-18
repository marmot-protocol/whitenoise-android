package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton

internal const val LEARN_PROGRESS_TAG = "learn.progress"

// A quiet track: the filled part reads as position without competing with the next step button.
private const val PROGRESS_TRACK_ALPHA = 0.12f
private const val PROGRESS_FILL_ALPHA = 0.6f

/**
 * Where the reader is: a thin track filled to the reader's position, the position as text, the screen list and the
 * next step, which names the screen that follows or reads Done on the last one.
 */
@Suppress("FunctionNaming")
@Composable
internal fun LearnScreenFooter(
    index: Int,
    count: Int,
    nextTitle: String?,
    onShowScreens: () -> Unit,
    onContinue: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(start = 24.dp, top = 8.dp, end = 24.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LearnScreenProgress((index + 1f) / count.coerceAtLeast(1))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.learn_screen_position, index + 1, count),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant,
            )
            TextButton(onShowScreens, Modifier.heightIn(min = 48.dp).testTag(LEARN_TOPICS_BUTTON_TAG)) {
                Icon(
                    painterResource(R.drawable.ic_menu_book),
                    contentDescription = null,
                    modifier = Modifier.padding(end = 8.dp).size(18.dp),
                )
                Text(stringResource(R.string.learn_all_topics))
            }
        }
        key(index) {
            WhiteNoiseButton(onContinue, Modifier.fillMaxWidth().testTag(LEARN_NEXT_BUTTON_TAG)) {
                Text(
                    if (nextTitle == null) {
                        stringResource(R.string.done)
                    } else {
                        stringResource(R.string.learn_next_chapter, nextTitle)
                    },
                )
            }
        }
    }
}

/** Draws the position quietly, with the adjacent text carrying the accessible progress value. */
@Suppress("FunctionNaming")
@Composable
private fun LearnScreenProgress(target: Float) {
    val progress by animateFloatAsState(target, label = "learnProgress")
    val onSurface = MaterialTheme.colorScheme.onSurface
    Box(
        Modifier
            .fillMaxWidth()
            .height(2.dp)
            .clip(CircleShape)
            .background(onSurface.copy(alpha = PROGRESS_TRACK_ALPHA))
            .testTag(LEARN_PROGRESS_TAG)
            .clearAndSetSemantics { },
    ) {
        Box(
            Modifier
                .fillMaxWidth(progress)
                .fillMaxHeight()
                .clip(CircleShape)
                .background(onSurface.copy(alpha = PROGRESS_FILL_ALPHA)),
        )
    }
}
