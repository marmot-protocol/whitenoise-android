package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.ImageSearchResult
import dev.ipf.whitenoise.android.ui.theme.Radii
import dev.ipf.whitenoise.android.ui.theme.ScrimAlpha

/** The thumbnail at [url], a spinner while it loads, or a picture icon when it can't be loaded. */
@Composable
private fun TileThumbnail(
    url: String,
    imageLoader: suspend (String) -> ImageBitmap?,
    imageCacheLookup: (String) -> ImageBitmap?,
) {
    var image by remember(url) { mutableStateOf(imageCacheLookup(url)) }
    var loading by remember(url) { mutableStateOf(image == null) }
    LaunchedEffect(url) {
        if (loading) {
            image = imageLoader(url)
            loading = false
        }
    }
    val bitmap = image
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    } else if (loading) {
        CircularProgressIndicator(
            modifier = Modifier.size(20.dp),
            strokeWidth = 2.dp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        Icon(
            painterResource(R.drawable.ic_image),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(28.dp),
        )
    }
}

/** The footer's text size without any scaling; a longer label at a larger text size may shrink back to this. */
private val FooterText = 11.dp

/** Above this text size the source and the size no longer fit beside each other. */
private val LargeFooterText = 12.dp

/** Vertical place of the icon or spinner above a two-line footer; 0 is the centre and -1 the top. */
private const val RAISED_ICON_BIAS = -0.6f

/**
 * Footer strip with the source [host] and the pixel dimensions [dims]: beside each other, where the source gets all
 * the width the dimensions leave, or one above the other with [largeText].
 *
 * Surfacing the host helps avoid picking trackable hotlinked images by mistake; the dimensions hint at "is this big
 * enough to use as an avatar" before the user commits.
 */
@Composable
private fun TileFooter(
    host: String?,
    dims: String?,
    largeText: Boolean,
    modifier: Modifier,
) {
    val strip =
        modifier
            .fillMaxWidth()
            .background(Color.Black.copy(alpha = ScrimAlpha.TILE))
            .padding(horizontal = 6.dp, vertical = 4.dp)
    if (largeText) {
        Column(strip) {
            if (host != null) LargeFooterLine(host)
            if (dims != null) LargeFooterLine(dims)
        }
        return
    }
    Row(
        modifier = strip,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (host != null) {
            Text(
                host,
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        if (dims != null) {
            Text(
                dims,
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
            )
        }
    }
}

/** One full-width footer line at the chosen text size, shrunk only as far as [text] needs to fit the tile. */
@Composable
private fun LargeFooterLine(text: String) {
    val style = MaterialTheme.typography.labelSmall
    val smallest = with(LocalDensity.current) { FooterText.toSp() }
    Text(
        text,
        color = Color.White,
        autoSize = TextAutoSize.StepBased(minFontSize = smallest, maxFontSize = style.fontSize),
        // Relative, so a shrunk line also takes less height.
        style = style.copy(lineHeight = 1.2.em),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/** One image search result as a selectable rounded tile, outlined in the primary colour while staged. */
@Composable
internal fun GroupImageSearchTile(
    hit: ImageSearchResult,
    isSelected: Boolean,
    imageLoader: suspend (String) -> ImageBitmap?,
    imageCacheLookup: (String) -> ImageBitmap?,
    onTap: () -> Unit,
) {
    val borderColor =
        if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    val resultDescription = hit.title.ifBlank { hit.sourceHost.orEmpty() }
    // Surface(onClick) clips the press highlight to the tile's rounded corners.
    Surface(
        onClick = onTap,
        modifier =
            Modifier
                .aspectRatio(1f)
                // TalkBack: announce the current selection so users hear
                // which thumbnail is staged. Without this, the only cue is
                // the border color change, which is inaccessible.
                .semantics {
                    selected = isSelected
                    contentDescription = resultDescription
                },
        shape = RoundedCornerShape(Radii.sm),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(if (isSelected) 2.dp else 1.dp, borderColor),
    ) {
        val host = hit.sourceHost?.takeIf { it.isNotBlank() }
        val dims = hit.dimensionsLabel?.takeIf { it.isNotBlank() }
        // The app's text size scales the type, the system's scales the density; the size in pixels includes both.
        val largeText =
            with(LocalDensity.current) {
                MaterialTheme.typography.labelSmall.fontSize
                    .toPx() > LargeFooterText.toPx()
            }
        // The two lines of a large footer need the lower half, so the icon or spinner moves above them.
        val raised = largeText && host != null && dims != null
        Box(contentAlignment = if (raised) BiasAlignment(0f, RAISED_ICON_BIAS) else Alignment.Center) {
            TileThumbnail(hit.thumbnailUrl ?: hit.imageUrl, imageLoader, imageCacheLookup)
            if (host != null || dims != null) TileFooter(host, dims, largeText, Modifier.align(Alignment.BottomCenter))
        }
    }
}
