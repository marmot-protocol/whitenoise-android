package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.zxing.common.BitMatrix
import dev.ipf.whitenoise.android.core.QrCodeEncoder

/** Black-on-white QR code on a large-corner white card sized from the available width. */
@Suppress("FunctionNaming")
@Composable
internal fun IdentityQrCodeSurface(
    value: String,
    availableWidth: Dp,
    contentDescription: String,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    val matrixSize =
        (availableWidth * IdentityCodeDefaults.QR_WIDTH_FRACTION)
            .coerceIn(IdentityCodeDefaults.QrMinSize, IdentityCodeDefaults.QrMaxSize) - 16.dp
    Surface(
        modifier = modifier.size(matrixSize + IdentityCodeDefaults.QrSurfaceInset * 2).testTag(testTag),
        shape = MaterialTheme.shapes.large,
        color = Color.White,
    ) {
        IdentityQrCode(
            content = value,
            contentDescription = contentDescription,
            modifier = Modifier.padding(IdentityCodeDefaults.QrSurfaceInset),
        )
    }
}

/** Builds one cached Compose [Path] for [matrix] by merging contiguous dark modules per row. */
internal fun BitMatrix.toQrComposePath(
    cell: Float,
    offsetX: Float = 0f,
    offsetY: Float = 0f,
): Path =
    Path().apply {
        for (row in 0 until height) {
            val top = offsetY + row * cell
            val bottom = top + cell
            var column = 0
            while (column < width) {
                if (!this@toQrComposePath[column, row]) {
                    column++
                    continue
                }
                val start = column
                while (column < width && this@toQrComposePath[column, row]) column++
                addRect(Rect(offsetX + start * cell, top, offsetX + column * cell, bottom))
            }
        }
    }

/**
 * Encodes [content] once per non-blank value and draws it edge to edge inside the given bounds using a single cached
 * [Path] via [drawWithCache]. While [content] is blank (waiting for an off-main npub warm), renders a centered loading
 * indicator without announcing a ready QR code to assistive services.
 */
@Suppress("FunctionNaming")
@Composable
private fun IdentityQrCode(
    content: String,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val matrix =
        remember(content) {
            content.takeIf(String::isNotBlank)?.let { QrCodeEncoder.moduleMatrix(it, marginModules = 0) }
        }
    if (matrix == null) {
        Box(modifier = modifier.aspectRatio(1f), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
                modifier = Modifier.size(28.dp),
                strokeWidth = 2.5.dp,
                color = Color.Black,
            )
        }
        return
    }
    // Drawn as one cached Path across the whole box so each frame issues a single drawPath call with crisp modules.
    Box(
        modifier =
            modifier
                .aspectRatio(1f)
                .semantics { this.contentDescription = contentDescription }
                .drawWithCache {
                    val cell = size.minDimension / matrix.width
                    val path = matrix.toQrComposePath(cell)
                    onDrawBehind {
                        drawRect(Color.White)
                        drawPath(path, Color.Black)
                    }
                },
    )
}

/** Geometry the identity surfaces share: the QR surface's size band. */
internal object IdentityCodeDefaults {
    val QrSurfaceInset = 12.dp
    val QrMinSize = 248.dp
    val QrMaxSize = 376.dp
    const val QR_WIDTH_FRACTION = 0.81f
}
