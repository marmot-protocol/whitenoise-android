package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R

internal const val RELAY_COUNT_GUIDANCE_TAG = "relays.count.guidance"

/** Shows the number of relay rows presented below, or the plain heading while the lists are unavailable. */
internal fun LazyListScope.accountRelaysHeading(count: Int?) {
    item(key = "search.Relays.5") {
        val title =
            if (count == null) {
                stringResource(R.string.profile_relays)
            } else {
                stringResource(R.string.relay_count_heading_with_total, count)
            }
        SettingsSection(title)
    }
}

/** Closes the account's relays with what relays do and general advice on how many to keep. */
internal fun LazyListScope.accountRelaysFooter() {
    item(key = "search.Relays.7") { SettingsExplainer(stringResource(R.string.relays_explanation)) }
    item(key = RELAY_COUNT_GUIDANCE_TAG) {
        SettingsExplainer(
            stringResource(R.string.relay_count_guidance),
            modifier = Modifier.testTag(RELAY_COUNT_GUIDANCE_TAG),
        )
    }
}
