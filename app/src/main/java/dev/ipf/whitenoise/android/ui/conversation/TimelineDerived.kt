package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.TimelineMessage

/**
 * [derive] applied to the controller's loaded timeline. The caller reads only the result, so a new timeline recomposes
 * it just when the result differs: an ordinary message no longer recomposes the composer's agent reads. [keys] are the
 * other inputs [derive] uses.
 */
@Composable
internal fun <T> rememberTimelineDerived(
    controller: ConversationController,
    vararg keys: Any?,
    derive: (List<TimelineMessage>) -> T,
): T = remember(controller, *keys) { derivedStateOf { derive(controller.timeline) } }.value
