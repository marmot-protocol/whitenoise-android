@file:Suppress("FunctionNaming") // Unit-returning Compose controls use the established PascalCase convention.

package dev.ipf.whitenoise.android.translation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.ConfirmDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Offers automatic translation once, when a verified compatible Offline Translator is first found while nobody has
 * chosen. Installing the engine and returning to White Noise is enough to see it; accepting also records the provider
 * notice, since the offer shows it. Declining is final, and the settings switch stays available.
 */
@Composable
internal fun TranslationDiscoveryOffer(
    preferences: TranslationPreferences,
    routeActive: Boolean,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var refresh by remember { mutableIntStateOf(0) }
    var offer by remember { mutableStateOf(false) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh++ }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(routeActive, refresh) {
        offer = false
        if (!routeActive || !preferences.discoveryOfferPending()) return@LaunchedEffect
        val found =
            withContext(Dispatchers.IO) {
                runCatching { discoverOfflineTranslator(context.applicationContext) }.isSuccess
            }
        offer = found && preferences.discoveryOfferPending()
    }
    if (offer) {
        TranslationDiscoveryOfferDialog(
            onEnable = {
                preferences.answerDiscoveryOffer(enable = true)
                offer = false
            },
            onDecline = {
                preferences.answerDiscoveryOffer(enable = false)
                offer = false
            },
        )
    }
}

/** The one-time question, with the provider's logging notice inside it. */
@Composable
internal fun TranslationDiscoveryOfferDialog(
    onEnable: () -> Unit,
    onDecline: () -> Unit,
) {
    ConfirmDialog(
        title = stringResource(R.string.translation_offer_title),
        message =
            stringResource(R.string.translation_offer_message) + "\n\n" +
                stringResource(R.string.translation_privacy_warning),
        confirmLabel = stringResource(R.string.translation_offer_enable),
        dismissLabel = stringResource(R.string.translation_offer_dismiss),
        onConfirm = onEnable,
        onDismiss = onDecline,
    )
}
