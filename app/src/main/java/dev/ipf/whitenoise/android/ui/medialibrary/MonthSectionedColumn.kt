package dev.ipf.whitenoise.android.ui.medialibrary

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.rememberSurfaceContainerLowBackdrop
import dev.ipf.whitenoise.android.ui.common.trackWhiteNoiseHeader
import dev.ipf.whitenoise.android.ui.settings.SettingsNativeViewport
import java.time.ZoneId

/**
 * Month-sectioned list shared by the voice, file and link tabs, keyed stably by [keyOf]. Each [row] gets the time zone
 * of its section, so its date always agrees with the heading above it.
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun <T> MonthSectionedColumn(
    sections: List<MediaMonthSection<T>>,
    listState: LazyListState,
    emptyLabel: String,
    keyOf: (T) -> Any,
    messageIdOf: (T) -> String?,
    onJumpToMessage: (String) -> Unit,
    row: @Composable (T, ZoneId) -> Unit,
) {
    if (sections.isEmpty()) {
        SharedContentEmptyState(emptyLabel)
        return
    }
    SettingsNativeViewport { viewport ->
        WhiteNoiseLazyColumn(
            state = listState,
            contentPadding = PaddingValues(bottom = 24.dp),
            backdrop = rememberSurfaceContainerLowBackdrop(),
            modifier = Modifier.fillMaxSize().then(viewport).trackWhiteNoiseHeader(listState),
        ) {
            sections.forEach { section ->
                item(key = "header-${section.sectionKey}") {
                    Text(
                        monthLabel(section.monthKey, LocalConfiguration.current.locales[0]),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(16.dp).semantics { heading() },
                    )
                }
                items(section.items, key = { keyOf(it) }) { item ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                        row(item, section.zone)
                        messageIdOf(item)?.let { messageId ->
                            TextButton(
                                onClick = { onJumpToMessage(messageId) },
                                modifier = Modifier.testTag("shared.message.${keyOf(item)}"),
                            ) { Text(stringResource(R.string.shared_content_go_to_message)) }
                        }
                    }
                }
            }
        }
    }
}
