@file:Suppress("FunctionNaming") // Composable functions use framework naming.

package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ClipboardPasteAffordance
import dev.ipf.whitenoise.android.ui.common.SystemPasteIconButton
import dev.ipf.whitenoise.android.ui.common.plainText
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCanOfferPaste
import dev.ipf.whitenoise.android.ui.common.withPrimaryClipForPaste

/** Trailing paste / scan action of the public identifier field. */
@Composable
internal fun PublicIdentifierFieldTrailingAction(
    value: String,
    enabled: Boolean = true,
    allowHexPublicKey: Boolean = true,
    clipboardInput: ((String?) -> String?)? = null,
    onValueChange: (String) -> Unit,
) {
    val context = LocalContext.current
    val clipboardManager =
        remember(context) {
            ContextCompat.getSystemService(context, android.content.ClipboardManager::class.java)
        }
    val canOfferPaste = rememberClipboardCanOfferPaste(clipboardManager)

    when {
        value.isNotEmpty() -> {
            IconButton(onClick = { onValueChange("") }, enabled = enabled) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.clear))
            }
        }
        canOfferPaste -> {
            SystemPasteIconButton(
                onPaste = {
                    clipboardManager.withPrimaryClipForPaste { clip ->
                        val clipboardText = clip.plainText(context)
                        val pasteValue =
                            if (clipboardInput != null) {
                                clipboardInput(clipboardText)
                            } else {
                                ClipboardPasteAffordance.pasteValue(clipboardText, allowHexPublicKey)
                            }
                        if (pasteValue != null) onValueChange(pasteValue)
                    }
                },
                enabled = enabled,
            ) {
                Icon(
                    painterResource(R.drawable.ic_content_paste),
                    contentDescription = stringResource(R.string.paste),
                )
            }
        }
    }
}
