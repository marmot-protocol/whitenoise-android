package dev.ipf.whitenoise.android.ui.conversation.media

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll

/**
 * Offers the pictures that would have to come from websites. It sits above the page, where the sender's markup cannot
 * reach it, and names the one website or how many there are. The viewer behind it is black in every theme, so none of
 * its colours come from the theme.
 */
@Composable
@Suppress("FunctionNaming")
internal fun HtmlPictureBar(
    state: HtmlDocumentState,
    onDownload: () -> Unit,
) {
    if (state.waiting.isEmpty()) return
    val count = state.waiting.size
    val websites = state.waitingWebsites()
    val listed = needsWebsiteList(websites)
    val style = MaterialTheme.typography.bodyMedium
    val name = if (listed) "" else isolatedWebsite(websites.single())
    TextBesideButton(
        modifier = Modifier.fillMaxWidth().background(Color.Black).padding(horizontal = 12.dp, vertical = 8.dp),
        unbroken = rememberTextMeasurer().measure(name, style, softWrap = false).size.width,
    ) {
        Column(
            Modifier
                .fadingVerticalScroll()
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        ) {
            Text(
                when {
                    websites.size > 1 ->
                        pluralStringResource(R.plurals.document_pictures_from_sites, count, count, websites.size)
                    listed ->
                        pluralStringResource(R.plurals.document_pictures_from_one_site, count, count)
                    else ->
                        pluralStringResource(
                            R.plurals.document_pictures_from_site,
                            count,
                            count,
                            name,
                        )
                },
                color = Color.White,
                style = style.inWordingOrder(),
            )
            if (state.downloadFailed && !state.downloading) {
                Text(
                    stringResource(R.string.document_pictures_failed),
                    color = Color.White,
                    style = MaterialTheme.typography.bodySmall.inWordingOrder(),
                )
            }
        }
        DownloadButton(busy = state.downloading, onDownload)
    }
}

/** The websites the waiting pictures come from. */
internal fun HtmlDocumentState.waitingWebsites() = waiting.map { it.website }.distinct()

/** True when the bar cannot name every website in full, so that a list has to do it before anything is requested. */
internal fun needsWebsiteList(names: List<String>) = names.size > 1 || names.any { it.length > MAX_BAR_WEBSITE }

/** White on black with a thin outline. A press or keyboard focus thickens the outline instead of filling the button. */
@Composable
@Suppress("FunctionNaming")
private fun DownloadButton(
    busy: Boolean,
    onDownload: () -> Unit,
) {
    val interactions = remember { MutableInteractionSource() }
    val pressed by interactions.collectIsPressedAsState()
    val focused by interactions.collectIsFocusedAsState()
    CompositionLocalProvider(LocalRippleConfiguration provides null) {
        OutlinedButton(
            onClick = onDownload,
            modifier = Modifier.heightIn(min = 36.dp),
            enabled = !busy,
            colors =
                ButtonDefaults.outlinedButtonColors(
                    containerColor = Color.Black,
                    contentColor = Color.White,
                    disabledContainerColor = Color.Black,
                    disabledContentColor = Color.White,
                ),
            border =
                BorderStroke(
                    if (pressed || focused) 2.dp else 1.dp,
                    Color.White.copy(alpha = if (busy) BUSY_OUTLINE_ALPHA else 1f),
                ),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
            interactionSource = interactions,
        ) {
            if (busy) {
                CircularProgressIndicator(
                    Modifier.padding(end = 8.dp).size(18.dp),
                    color = Color.White,
                    strokeWidth = 2.dp,
                    trackColor = Color.Transparent,
                )
            }
            Text(
                stringResource(
                    if (busy) R.string.document_pictures_downloading else R.string.document_pictures_download,
                ),
            )
        }
    }
}

private const val BUSY_OUTLINE_ALPHA = 0.38f

// Longer names would fill a short window at a large text size.
private const val MAX_BAR_WEBSITE = 40

/**
 * Puts the first child at the start and the second at the end of one row. The second goes below when the first would
 * have to break a word to fit beside it, or would get less room than the width [unbroken], so a website name can always
 * be read in full. The first scrolls when the window is too low for both, so the second is always in view.
 */
@Composable
@Suppress("FunctionNaming")
private fun TextBesideButton(
    modifier: Modifier,
    unbroken: Int,
    content: @Composable () -> Unit,
) = Layout(content, modifier) { (words, action), constraints ->
    val loose = constraints.copy(minWidth = 0, minHeight = 0)
    val gap = 12.dp.roundToPx()
    val button = action.measure(loose)
    val room = constraints.maxWidth - button.width - gap
    val beside = maxOf(unbroken, words.minIntrinsicWidth(constraints.maxHeight)) <= room
    val text = words.measure(if (beside) loose.copy(maxWidth = room) else loose.offset(vertical = -button.height))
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
        title = {
            val single = websites.size == 1
            val title = if (single) R.string.document_pictures_site_title else R.string.document_pictures_sites_title
            Text(stringResource(title))
        },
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
