package dev.ipf.whitenoise.android.ui.qr

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.QrCodeEncoder
import dev.ipf.whitenoise.android.ui.settings.toQrComposePath
import dev.ipf.whitenoise.android.ui.theme.Radii

/**
 * A QR code drawn directly from [QrCodeEncoder.moduleMatrix] on a white rounded frame so it renders on Frame 1
 * without a spinner or multi-megabyte bitmap allocation and stays crisp in every theme.
 */
@Suppress("FunctionNaming")
@Composable
internal fun QrCodeImage(
    content: String,
    contentDescription: String = stringResource(R.string.profile_qr_code),
) {
    val matrix =
        remember(content) {
            content.takeIf(String::isNotBlank)?.let { QrCodeEncoder.moduleMatrix(it) }
        }

    Surface(color = Color.White, shape = RoundedCornerShape(Radii.lg)) {
        Box(
            modifier =
                Modifier
                    .size(257.dp)
                    .padding(16.dp)
                    .semantics { this.contentDescription = contentDescription }
                    .drawWithCache {
                        val path =
                            matrix?.let { bitMatrix ->
                                val side = size.minDimension
                                val cell = side / bitMatrix.width
                                val offsetX = (size.width - side) / 2f
                                val offsetY = (size.height - side) / 2f
                                bitMatrix.toQrComposePath(cell, offsetX, offsetY)
                            }
                        onDrawBehind {
                            drawRect(Color.White)
                            if (path != null) drawPath(path, Color.Black)
                        }
                    },
        )
    }
}
