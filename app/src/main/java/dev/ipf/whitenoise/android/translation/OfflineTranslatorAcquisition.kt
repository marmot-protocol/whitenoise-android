@file:Suppress("FunctionNaming") // Unit-returning Compose controls use the established PascalCase convention.

package dev.ipf.whitenoise.android.translation

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.openExternalStoreListing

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
internal fun offlineTranslatorInstalled(context: Context): Boolean =
    hasVerifiedOfflineTranslatorPackage(context) &&
        runCatching { context.packageManager.getLaunchIntentForPackage(OFFLINE_TRANSLATOR_PACKAGE) != null }
            .getOrDefault(false)

/**
 * Opens the installed publisher-signed engine for model management, even a version White Noise cannot translate
 * with. If the package is absent or fails the pinned signer check, it refuses to launch the package and instead
 * opens [route] in a new task: the Zapstore app, then the same listing in a browser, then the GitHub release.
 * Every intent names only a package or a public page, never message text or translation arguments. Returns false
 * when no app could open any of them.
 */
internal fun openOfflineTranslator(
    context: Context,
    route: OfflineTranslatorRoute = offlineTranslatorRoute(),
    startActivity: (Intent) -> Unit = context::startActivity,
): Boolean {
    val launch =
        if (hasVerifiedOfflineTranslatorPackage(context)) {
            runCatching { context.packageManager.getLaunchIntentForPackage(OFFLINE_TRANSLATOR_PACKAGE) }
                .getOrNull()
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            null
        }
    if (launch != null && runCatching { startActivity(launch) }.isSuccess) return true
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
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshToken by remember { mutableIntStateOf(0) }
    var openFailed by remember { mutableStateOf(false) }
    val engineInstalled = remember(context, refreshToken, installed) { installed(context) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refreshToken++ }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val label = if (engineInstalled) R.string.translation_open_engine else R.string.translation_install_engine
    Column(modifier) {
        TextButton(onClick = { openFailed = !onOpen() }, modifier = Modifier.testTag("translation.engine")) {
            Text(stringResource(label))
        }
        if (openFailed) {
            Text(
                stringResource(R.string.translation_install_open_failed),
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
