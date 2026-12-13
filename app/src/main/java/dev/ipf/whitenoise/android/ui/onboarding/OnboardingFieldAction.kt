@file:Suppress("FunctionNaming") // Compose UI functions follow the framework naming convention.

package dev.ipf.whitenoise.android.ui.onboarding

import android.content.ClipData
import android.content.ClipboardManager
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.SystemPasteIconButton
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCanOfferPaste
import dev.ipf.whitenoise.android.ui.common.withPrimaryClipForPaste

/** Keep one stable action slot for contacts and keys. Read the clip only on an explicit paste. */
@Composable
internal fun OnboardingFieldAction(
    empty: Boolean,
    onClear: () -> Unit,
    onPaste: (ClipData) -> Unit,
) {
    val inset = Modifier.padding(horizontal = 4.dp)
    if (empty) {
        val context = LocalContext.current
        val clipboard = remember(context) { ContextCompat.getSystemService(context, ClipboardManager::class.java) }
        if (!rememberClipboardCanOfferPaste(clipboard)) return
        SystemPasteIconButton(
            onPaste = { clipboard.withPrimaryClipForPaste(onPaste) },
            modifier = inset,
        ) {
            Icon(painterResource(R.drawable.ic_content_paste), stringResource(R.string.paste))
        }
    } else {
        IconButton(onClick = onClear, modifier = inset) {
            Icon(painterResource(R.drawable.ic_close), stringResource(R.string.clear))
        }
    }
}
