@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.ipf.marmotkit.SiblingChatRecoveryStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDropdownMenu
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** Opens review of the current repair offer in the conversation. */
@Composable
internal fun SiblingRepairOfferReview(
    offer: SiblingChatRecoveryStatusFfi,
    busy: Boolean,
    onAnswerOffer: (SiblingChatRecoveryStatusFfi, Boolean) -> Unit,
) {
    var reviewing by remember(offer, busy) { mutableStateOf(false) }
    Box {
        WhiteNoiseOutlinedButton(onClick = { reviewing = true }, enabled = !busy) {
            Text(stringResource(R.string.chat_repair_review))
        }
        SiblingRepairOfferMenu(offer, reviewing, onDismiss = { reviewing = false }, onAnswer = onAnswerOffer)
    }
}

/** Dismissing the menu leaves the current offer pending. Only selecting an item answers it. */
@Composable
internal fun SiblingRepairOfferMenu(
    offer: SiblingChatRecoveryStatusFfi,
    expanded: Boolean,
    onDismiss: () -> Unit,
    onAnswer: (SiblingChatRecoveryStatusFfi, Boolean) -> Unit,
) {
    WhiteNoiseDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        anchorSpacing = WhiteNoiseSpacing.Related,
        itemPadding = PaddingValues(horizontal = WhiteNoiseSpacing.FormField),
        items =
            listOf(
                WhiteNoiseMenuItem(
                    label = stringResource(R.string.accept),
                    onClick = { onAnswer(offer, true) },
                    icon = R.drawable.ic_check,
                ),
                WhiteNoiseMenuItem(
                    label = stringResource(R.string.decline),
                    onClick = { onAnswer(offer, false) },
                    icon = R.drawable.ic_close,
                ),
            ),
    )
}
