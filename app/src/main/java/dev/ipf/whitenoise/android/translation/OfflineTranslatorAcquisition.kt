@file:Suppress("FunctionNaming") // Unit-returning Compose controls use the established PascalCase convention.

package dev.ipf.whitenoise.android.translation

import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.openExternalStoreListing
import dev.ipf.whitenoise.android.ui.theme.Dimens

/**
 * The publisher's Zapstore app identity: kind 32267 app `dev.davidv.translator`, signed by the publisher key
 * `8eba32d745cf422b8470d44ea644c2b1213f6e6bf11f383c502c815adb9a588c` named in upstream `zapstore.yaml`, with
 * the relay.zapstore.dev hint. Unlike a package-name address, it pins the publisher as well as the app.
 */
internal const val OFFLINE_TRANSLATOR_ZAPSTORE_URL =
    "https://zapstore.dev/apps/naddr1qq2kgetk9ejxzanfv3mzuarjv9h8xmrpw3hhyqgcwaehxw309aex2mrp0yh85ctswd6x7un99" +
        "ejx2aszyz8t5vkhgh85y2uywr2yafjyc2cjz0mwd0c37wpu2qkgzkkmnfvgcqcyqqq8uzcdudkdh"

/** The GitHub fallback points to a verified release separately from installed-version support. */
private const val RECOMMENDED_OFFLINE_TRANSLATOR_RELEASE = "0.8.7"
internal const val OFFLINE_TRANSLATOR_RELEASE_URL =
    "https://github.com/DavidVentura/offline-translator/releases/tag/v" + RECOMMENDED_OFFLINE_TRANSLATOR_RELEASE

/** The version, APK signing-certificate SHA-256 and ABI last verified on the store listing. */
internal data class ReviewedStoreRelease(
    val versionName: String,
    val signer: String,
    val abi: String,
)

/**
 * Reviewed on 2026-12-02 from wss://relay.zapstore.dev. Release 36b29c75…a6a links the publisher's app
 * and asset 2c9bb75e…affc, the signed 0.8.7 arm64 APK. White Noise does not query the store at runtime.
 */
internal val offlineTranslatorZapstoreRelease =
    ReviewedStoreRelease(
        versionName = "0.8.7",
        signer = "2b3806e745d809018a51be58d0635ffc74cc9733439407ab1ed0424a4db3e1fb",
        abi = "arm64-v8a",
    )

/** Where someone without a usable engine is sent to get one. */
internal enum class OfflineTranslatorRoute { ZAPSTORE, GITHUB_RELEASE }

/**
 * Prefer Zapstore when its reviewed APK fits the device and passes the signer and minimum version checks.
 */
internal fun offlineTranslatorRoute(
    supportedAbis: Array<String> = Build.SUPPORTED_ABIS,
    zapstore: ReviewedStoreRelease = offlineTranslatorZapstoreRelease,
) = if (
    zapstore.abi in supportedAbis &&
    zapstore.signer == OFFLINE_TRANSLATOR_SIGNER &&
    OfflineTranslatorVersion.parseSupported(zapstore.versionName) != null
) {
    OfflineTranslatorRoute.ZAPSTORE
} else {
    OfflineTranslatorRoute.GITHUB_RELEASE
}

/**
 * Whether a launchable, publisher-signed engine is installed, whatever its version; the manifest declares its
 * package visible.
 */
internal fun offlineTranslatorInstalled(context: Context): Boolean {
    val provider = TranslationPreferences(context).provider()
    return verifiedTranslatorLaunchIntent(context, provider) != null
}

/** Open the selected app only if its installed signer matches its reviewed release. */
private fun verifiedTranslatorLaunchIntent(
    context: Context,
    provider: TranslationProvider,
): Intent? {
    if (!hasVerifiedOfflineTranslatorPackage(context, provider)) return null
    return runCatching { context.packageManager.getLaunchIntentForPackage(provider.packageName) }
        .getOrNull()
        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
}

internal const val PERFECT_TRANSLATOR_RELEASE_URL =
    "https://github.com/wilderko/perfect-offline-translator/releases/tag/v1.7.1"

/**
 * Opens the installed publisher-signed engine for model management, even a version White Noise cannot translate
 * with. If the package is absent or fails the pinned signer check, it refuses to launch the package and instead
 * opens the selected provider's reviewed release or store listing in a new task.
 * Every intent names only a package or a public page, never message text or translation arguments. Returns false
 * when no app could open any of them.
 */
internal fun openOfflineTranslator(
    context: Context,
    route: OfflineTranslatorRoute = offlineTranslatorRoute(),
    startActivity: (Intent) -> Unit = context::startActivity,
): Boolean {
    val provider = TranslationPreferences(context).provider()
    val launch = verifiedTranslatorLaunchIntent(context, provider)
    if (launch != null && runCatching { startActivity(launch) }.isSuccess) return true
    if (provider == TranslationProvider.PERFECT_OFFLINE_TRANSLATOR) {
        return openExternalStoreListing(
            context,
            PERFECT_TRANSLATOR_RELEASE_URL,
            preferPackage = null,
            startActivity = startActivity,
        )
    }
    return when (route) {
        OfflineTranslatorRoute.ZAPSTORE ->
            openExternalStoreListing(
                context = context,
                listingUrl = OFFLINE_TRANSLATOR_ZAPSTORE_URL,
                fallbackUrls = listOf(OFFLINE_TRANSLATOR_RELEASE_URL),
                startActivity = startActivity,
            )
        OfflineTranslatorRoute.GITHUB_RELEASE ->
            openExternalStoreListing(
                context = context,
                listingUrl = OFFLINE_TRANSLATOR_RELEASE_URL,
                preferPackage = null,
                startActivity = startActivity,
            )
    }
}

/**
 * The engine action shared by translation settings and composer recovery. The label follows installation
 * state, which refreshes when the screen resumes.
 */
@Composable
internal fun OfflineTranslatorEngineAction(
    onOpen: () -> Boolean,
    modifier: Modifier = Modifier,
    installed: (Context) -> Boolean = ::offlineTranslatorInstalled,
) {
    val provider = rememberTranslationProvider()
    var openFailed by remember(provider) { mutableStateOf(false) }
    val engineInstalled = rememberTranslatorInstallStatus(provider, installed)
    Column(modifier) {
        TextButton(onClick = { openFailed = !onOpen() }, modifier = Modifier.testTag("translation.engine")) {
            Text(stringResource(provider.acquisitionLabel(engineInstalled)))
        }
        if (openFailed) {
            Text(
                stringResource(provider.acquisitionFailureLabel()),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

/** Offer model setup beside the active provider and refresh the action when Android resumes the chooser. */
@Composable
internal fun TranslationProviderSetupAction(provider: TranslationProvider) {
    val context = LocalContext.current
    val installed = rememberTranslatorInstallStatus(provider)
    val setupLabel = stringResource(provider.acquisitionLabel(installed))
    val setupText =
        stringResource(if (installed) R.string.translation_setup_open else R.string.translation_setup_install)
    val setupIcon = if (installed) R.drawable.ic_open_in_new else R.drawable.ic_download
    TextButton(
        modifier =
            Modifier.testTag("translation.engine").semantics {
                contentDescription = setupLabel
            },
        onClick = {
            if (!openOfflineTranslator(context)) {
                Toast.makeText(context, provider.acquisitionFailureLabel(), Toast.LENGTH_SHORT).show()
            }
        },
    ) {
        Icon(painterResource(setupIcon), contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.width(Dimens.spaceXs))
        Text(setupText)
    }
}

/** Recheck package state after returning from the store or provider app. */
@Composable
internal fun rememberTranslatorInstallStatus(
    provider: TranslationProvider,
    installed: (Context) -> Boolean = ::offlineTranslatorInstalled,
): Boolean {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshToken by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refreshToken++ }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return remember(context, provider, refreshToken, installed) { installed(context) }
}

/** Use the provider's name in the action and its accessibility description. */
internal fun TranslationProvider.acquisitionLabel(installed: Boolean): Int =
    when (this) {
        TranslationProvider.OFFLINE_TRANSLATOR ->
            if (installed) R.string.translation_open_engine else R.string.translation_install_engine
        TranslationProvider.PERFECT_OFFLINE_TRANSLATOR ->
            if (installed) R.string.translation_open_perfect else R.string.translation_install_perfect
    }

/** A failed intent gives recovery instructions for the selected provider. */
internal fun TranslationProvider.acquisitionFailureLabel(): Int =
    when (this) {
        TranslationProvider.OFFLINE_TRANSLATOR -> R.string.translation_install_open_failed
        TranslationProvider.PERFECT_OFFLINE_TRANSLATOR -> R.string.translation_perfect_open_failed
    }
