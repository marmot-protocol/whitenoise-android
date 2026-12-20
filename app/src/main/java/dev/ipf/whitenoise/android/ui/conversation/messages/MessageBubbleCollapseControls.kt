package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.clickable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick

/**
 * Extra probe height beyond [maxBodyHeightPx] so one line past [MESSAGE_COLLAPSE_LINE_LIMIT] can
 * measure and signal overflow. Production derives [maxBodyHeightPx] from this line limit, making
 * the rounded-up quotient one current scaled line height.
 */
internal fun bubbleCollapseOverflowProbePx(maxBodyHeightPx: Int): Int =
    ((maxBodyHeightPx + MESSAGE_COLLAPSE_LINE_LIMIT - 1) / MESSAGE_COLLAPSE_LINE_LIMIT).coerceAtLeast(1)

/** Inline "Read more" button shown beneath a collapsed bubble body. */
@Composable
@Suppress("FunctionNaming") // Compose UI entry points use PascalCase.
internal fun BubbleReadMoreAction(
    label: String,
    contentColor: Color,
    onExpand: () -> Unit,
    onExpandAt: ((Rect?) -> Unit)? = null,
) {
    val (originModifier, expand) = rememberMeasuredControlClick { origin -> onExpandAt?.invoke(origin) ?: onExpand() }
    Text(
        label,
        style = MaterialTheme.typography.bodyLarge,
        color = contentColor,
        fontWeight = FontWeight.Bold,
        modifier =
            Modifier.then(originModifier).clickable(
                onClickLabel = label,
                role = Role.Button,
                onClick = expand,
            ),
    )
}
