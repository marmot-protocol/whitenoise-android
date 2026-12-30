package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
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
import dev.ipf.whitenoise.android.ui.theme.ScrimAlpha

/** The spinner a loading photo has in a chat, over the page while its pictures arrive. It moves nothing. */
@Composable
@Suppress("FunctionNaming")
internal fun HtmlPictureProgress(modifier: Modifier) {
    val label = stringResource(R.string.document_pictures_downloading)
    Box(
        modifier
            .size(48.dp)
            .background(Color.Black.copy(alpha = ScrimAlpha.AFFORDANCE), CircleShape)
            .semantics {
                contentDescription = label
                liveRegion = LiveRegionMode.Polite
            },
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(Modifier.size(24.dp), color = Color.White, strokeWidth = 2.5.dp)
    }
}

/** Lists every website that will see a request, before any of them does. */
@Composable
@Suppress("FunctionNaming")
internal fun HtmlPictureWebsites(
    websites: List<String>,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val title = if (websites.size == 1) R.string.document_pictures_website else R.string.document_pictures_websites
    WhiteNoiseAlertDialog(
        ownerKey = websites,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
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
                Text(stringResource(R.string.document_pictures_allow))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** A website name read left to right inside text of either direction. */
private fun isolatedWebsite(website: String) = "\u2066$website\u2069"
