package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp

internal val ActionMenuBackdropBlurRadius = 24.dp

/**
 * Blurs the conversation behind an open message action menu.
 *
 * [menuOpen] is read inside the layer block, so opening or closing the menu
 * updates only this layer instead of recomposing the whole conversation scaffold.
 * The layer matches `Modifier.blur(radius)` with the default rectangle edge
 * treatment, which also keeps a clipping layer while the radius is zero.
 */
internal fun Modifier.actionMenuBackdropBlur(menuOpen: () -> Boolean): Modifier =
    graphicsLayer {
        val radiusPx = ActionMenuBackdropBlurRadius.toPx()
        renderEffect = if (menuOpen()) BlurEffect(radiusPx, radiusPx, TileMode.Clamp) else null
        shape = RectangleShape
        clip = true
    }
