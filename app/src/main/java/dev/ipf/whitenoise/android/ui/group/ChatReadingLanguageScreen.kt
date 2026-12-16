@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.group

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold

internal const val CHAT_READING_LANGUAGE_SCREEN_TAG = "chat_reading_language.screen"
internal const val CHAT_READING_LANGUAGE_GROUP_TAG = "chat_reading_language.group"

/** Per-chat reading settings for this device. */
@Composable
internal fun ChatReadingLanguageScreen(
    inputs: GroupDetailsOverviewInputs,
    onBack: () -> Unit,
) {
    SettingsScaffold(
        title = stringResource(R.string.chat_reading_and_language),
        onBack = onBack,
        modifier = Modifier.testTag(CHAT_READING_LANGUAGE_SCREEN_TAG),
    ) {
        SettingsList {
            item(key = "reading_group") {
                SettingsGroup(
                    modifier = Modifier.testTag(CHAT_READING_LANGUAGE_GROUP_TAG),
                    destination = "reading-language",
                    surface = "reading-controls",
                ) {
                }
            }
        }
    }
}

/** Concise status summary for the Reading & language hub row on chat details. */
@Composable
internal fun chatReadingLanguageSummary(): String = stringResource(R.string.chat_reading_default)
