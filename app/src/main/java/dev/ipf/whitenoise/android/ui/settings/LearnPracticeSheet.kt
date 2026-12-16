package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetInset
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

internal const val LEARN_PRACTICE_SHEET_TAG = "learn.practiceSheet"

private const val PRACTICE_STATE_KEY = "practice"
private val PRACTICE_HEADROOM = 96.dp

/**
 * The practice chat, opened from the Reply, react and more rows. [state] keeps the reader's edits, deletions and
 * reply between openings and across recreation for as long as the tour is open.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Suppress("FunctionNaming")
@Composable
internal fun LearnPracticeSheet(
    state: SaveableStateHolder,
    onDismiss: () -> Unit,
) {
    WhiteNoiseModalBottomSheet(onDismissRequest = onDismiss, modifier = Modifier.testTag(LEARN_PRACTICE_SHEET_TAG)) {
        WhiteNoiseSheetHeader(title = stringResource(R.string.learn_demo_label), onClose = onDismiss)
        Column(
            Modifier
                .weight(1f, fill = false)
                .fillMaxWidth()
                .fadingVerticalScroll(rememberScrollState())
                .padding(start = WhiteNoiseSheetInset, end = WhiteNoiseSheetInset, bottom = WhiteNoiseSpacing.Section),
        ) {
            // The first bubble's reaction rail needs room above it when the message menu opens.
            Spacer(Modifier.height(PRACTICE_HEADROOM))
            state.SaveableStateProvider(PRACTICE_STATE_KEY) { LearnMessageDemo() }
        }
    }
}
