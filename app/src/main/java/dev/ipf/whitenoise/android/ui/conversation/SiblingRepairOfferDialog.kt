@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation

import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextDirection
import dev.ipf.marmotkit.SiblingChatRecoveryStatusFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll

/** Opens review of the current repair offer in the conversation. */
@Composable
internal fun SiblingRepairOfferReview(
    offer: SiblingChatRecoveryStatusFfi,
    busy: Boolean,
    onAnswerOffer: (SiblingChatRecoveryStatusFfi, Boolean) -> Unit,
) {
    var reviewing by remember(offer, busy) { mutableStateOf(false) }
    WhiteNoiseOutlinedButton(onClick = { reviewing = true }, enabled = !busy) {
        Text(stringResource(R.string.chat_repair_review))
    }
    if (reviewing) {
        SiblingRepairOfferDialog(offer, onClose = { reviewing = false }, onAnswer = onAnswerOffer)
    }
}

/** Both entry points show the consequences before the user answers. Back leaves the offer pending. */
@Composable
internal fun SiblingRepairOfferDialog(
    offer: SiblingChatRecoveryStatusFfi,
    onClose: () -> Unit,
    onAnswer: (SiblingChatRecoveryStatusFfi, Boolean) -> Unit,
) {
    /** Resets the owning entry before dispatch so a quick refusal leaves the offer actionable. */
    fun answer(confirm: Boolean) {
        onClose()
        onAnswer(offer, confirm)
    }

    WhiteNoiseAlertDialog(
        onDismissRequest = onClose,
        title = {
            Text(
                text = stringResource(R.string.chat_repair_offer_title),
                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
            )
        },
        text =
            if (offer.ownDeliveryAtRisk) {
                {
                    Text(
                        text = stringResource(R.string.chat_repair_offer_delivery_warning),
                        modifier = Modifier.fadingVerticalScroll(),
                        style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                    )
                }
            } else {
                null
            },
        confirmButton = {
            TextButton(onClick = { close { answer(true) } }, enabled = acceptsInput) {
                Text(stringResource(R.string.chat_repair_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = { close { answer(false) } }, enabled = acceptsInput) {
                Text(stringResource(R.string.decline))
            }
        },
    )
}
