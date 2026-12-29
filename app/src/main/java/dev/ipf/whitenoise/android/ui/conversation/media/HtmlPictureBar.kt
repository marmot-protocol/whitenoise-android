package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.theme.amoledOutlineBorder

/**
 * Offers the pictures that would have to come from websites. It sits above the page, where the sender's markup cannot
 * reach it, and names the one website or how many there are.
 */
@Composable
@Suppress("FunctionNaming")
internal fun HtmlPictureBar(
    state: HtmlDocumentState,
    onDownload: () -> Unit,
) {
    if (state.waiting.isEmpty()) return
    val count = state.waiting.size
    val websites = state.waiting.map { it.website }.distinct()
    TextBesideButton(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Column(Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Text(
                if (websites.size == 1) {
                    pluralStringResource(
                        R.plurals.document_pictures_from_site,
                        count,
                        count,
                        isolatedWebsite(websites.single()),
                    )
                } else {
                    pluralStringResource(R.plurals.document_pictures_from_sites, count, count, websites.size)
                },
                color = Color.White,
                style = MaterialTheme.typography.bodyMedium.inWordingOrder(),
            )
            if (state.downloadFailed && !state.downloading) {
                Text(
                    stringResource(R.string.document_pictures_failed),
                    color = Color.White,
                    style = MaterialTheme.typography.bodySmall.inWordingOrder(),
                )
            }
        }
        FilledTonalButton(
            onClick = onDownload,
            enabled = !state.downloading,
            border = amoledOutlineBorder(!state.downloading),
        ) {
            if (state.downloading) {
                CircularProgressIndicator(Modifier.padding(end = 8.dp).size(18.dp), strokeWidth = 2.dp)
            }
            Text(
                stringResource(
                    if (state.downloading) {
                        R.string.document_pictures_downloading
                    } else {
                        R.string.document_pictures_download
                    },
                ),
                color = if (state.downloading) Color.White else Color.Unspecified,
            )
        }
    }
}

/**
 * Puts the first child at the start and the second at the end of one row. The second goes below when the first would
 * have to break a word to fit beside it, so a website name can always be read in full.
 */
@Composable
@Suppress("FunctionNaming")
private fun TextBesideButton(
    modifier: Modifier,
    content: @Composable () -> Unit,
) = Layout(content, modifier) { (words, action), constraints ->
    val loose = constraints.copy(minWidth = 0, minHeight = 0)
    val gap = 12.dp.roundToPx()
    val button = action.measure(loose)
    val room = constraints.maxWidth - button.width - gap
    val beside = words.minIntrinsicWidth(constraints.maxHeight) <= room
    val text = words.measure(if (beside) loose.copy(maxWidth = room) else loose)
    val height = if (beside) maxOf(text.height, button.height) else text.height + button.height
    layout(constraints.maxWidth, height) {
        text.placeRelative(0, if (beside) (height - text.height) / 2 else 0)
        button.placeRelative(
            x = if (beside) constraints.maxWidth - button.width else 0,
            y = if (beside) (height - button.height) / 2 else text.height,
        )
    }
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
        title = { Text(stringResource(R.string.document_pictures_sites_title)) },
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

/** The wording sets the reading order, so a sentence stays intact, while the screen decides which side it sits on. */
@Composable
private fun TextStyle.inWordingOrder() =
    copy(
        textDirection = TextDirection.Content,
        textAlign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) TextAlign.Right else TextAlign.Left,
    )

/** A website name read left to right inside text of either direction. */
private fun isolatedWebsite(website: String) = "\u2066$website\u2069"
