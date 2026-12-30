package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll

/** The websites the waiting pictures come from. */
internal fun HtmlDocumentState.waitingWebsites() = waiting.map { it.website }.distinct()

/** A thin line over the top of the page while pictures arrive. It moves nothing. */
@Composable
@Suppress("FunctionNaming")
internal fun HtmlPictureProgress(modifier: Modifier) {
    val label = stringResource(R.string.document_pictures_downloading)
    LinearProgressIndicator(
        modifier.fillMaxWidth().height(2.dp).semantics {
            contentDescription = label
            liveRegion = LiveRegionMode.Polite
        },
        color = Color.White,
        trackColor = Color.Transparent,
    )
}

/** Lists every website that will see a request before any of them does. */
@Composable
@Suppress("FunctionNaming")
internal fun HtmlPictureWebsites(
    websites: List<String>,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    WhiteNoiseAlertDialog(
        ownerKey = websites,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.document_pictures_title)) },
        text = {
            Column(
                Modifier.heightIn(max = 240.dp).fadingVerticalScroll(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                websites.forEach { Text(isolatedWebsite(it), style = MaterialTheme.typography.bodyMedium) }
            }
        },
        confirmButton = {
            TextButton(onClick = { close { onConfirm() } }) {
                Text(stringResource(R.string.document_pictures_download))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** A website name read left to right inside text of either direction. */
private fun isolatedWebsite(website: String) = "\u2066$website\u2069"
