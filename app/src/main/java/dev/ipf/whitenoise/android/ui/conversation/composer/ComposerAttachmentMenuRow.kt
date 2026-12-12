@file:Suppress("FunctionNaming", "MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.common.rememberMeasuredControlClick
import dev.ipf.whitenoise.android.ui.design.PopupSurfaceMotion

/** Tracks a tapped Plus-menu item's post-exit action so Back pressed during exit cancels it. */
internal class QueuedComposerMenuAction {
    private var pending: (() -> Unit)? = null

    fun queue(action: () -> Unit) {
        pending = action
    }

    fun cancel(): Boolean {
        val hadPending = pending != null
        pending = null
        return hadPending
    }

    fun take(): (() -> Unit)? {
        val action = pending
        pending = null
        return action
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("LongParameterList")
internal fun ComposerAttachmentMenuRow(
    popupMotion: PopupSurfaceMotion,
    index: Int,
    itemCount: Int,
    item: WhiteNoiseMenuItem,
    queuedAction: QueuedComposerMenuAction,
    onDismiss: () -> Unit,
) {
    val (originModifier, activate) =
        rememberMeasuredControlClick { origin ->
            if (popupMotion.acceptsInput && item.enabled) {
                item.onOrigin?.invoke(origin)
                queuedAction.queue(item.onClick)
                popupMotion.close {
                    val action = queuedAction.take()
                    onDismiss()
                    action?.invoke()
                }
            }
        }
    DropdownMenuItem(
        text = { Text(item.label) },
        leadingIcon = { item.icon?.let { Icon(painterResource(it), null, Modifier.size(24.dp)) } },
        shape = MenuDefaults.itemShape(index, itemCount).shape,
        colors = MenuDefaults.selectableItemColors(),
        onClick = activate,
        modifier = item.modifier.then(originModifier),
    )
}
