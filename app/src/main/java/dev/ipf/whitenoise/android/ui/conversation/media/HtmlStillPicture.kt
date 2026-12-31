package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil

/**
 * The top of the page's still [bitmap] that fits its place. On a wide screen a photo's height is less than the still's,
 * so its lower edge could cut through a line there: the gap above that line then covers it.
 */
@Composable
@Suppress("FunctionNaming")
internal fun HtmlStillPicture(bitmap: Bitmap) {
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    var rows by remember(bitmap) { mutableIntStateOf(bitmap.height) }
    val gap by produceState<Int?>(null, bitmap, rows) {
        value =
            withContext(Dispatchers.Default) {
                bitmap.takeIf { rows < it.height }?.readable()?.lowestGap(rows)
            }
    }
    Image(
        bitmap = image,
        contentDescription = null,
        modifier =
            Modifier
                .fillMaxSize()
                .onSizeChanged { rows = bitmap.rowsIn(it) }
                .drawWithContent {
                    drawContent()
                    gap?.let { line ->
                        val top = line * size.width / bitmap.width
                        drawImage(
                            image = image,
                            srcOffset = IntOffset(0, line),
                            srcSize = IntSize(bitmap.width, 1),
                            dstOffset = IntOffset(0, top.toInt()),
                            dstSize = IntSize(size.width.toInt(), ceil(size.height - top).toInt().coerceAtLeast(0)),
                            // Smoothing would mix in the line below the gap.
                            filterQuality = FilterQuality.None,
                        )
                    }
                },
        alignment = Alignment.TopCenter,
        contentScale = ContentScale.Crop,
    )
}

/** How many lines of this still a place of [size] shows. Losing no more than the still's lower margin cuts nothing. */
private fun Bitmap.rowsIn(size: IntSize): Int {
    if (size.width == 0) return height
    val rows = (width.toLong() * size.height / size.width).toInt()
    return if (height - rows <= stillMargin) height else rows
}

/** The pixels of a stored still can be in graphics memory, which only a copy can be read from. */
private fun Bitmap.readable(): Bitmap? {
    val hidden = config == Bitmap.Config.HARDWARE
    return if (hidden) copy(Bitmap.Config.ARGB_8888, false) else this
}
