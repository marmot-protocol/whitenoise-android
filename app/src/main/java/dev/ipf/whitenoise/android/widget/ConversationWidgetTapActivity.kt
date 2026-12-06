package dev.ipf.whitenoise.android.widget

import android.app.KeyguardManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A private foreground PendingIntent target validates native identities before opening a route. */
class ConversationWidgetTapActivity : ComponentActivity() {
    /**
     * Opens the tapped chat once it is validated against the running app, or the app root otherwise. The launch
     * splash stays up while a stopped app starts, so the wait looks like an ordinary app launch, not a blank window.
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        var resolving = true
        installSplashScreen().setKeepOnScreenCondition { resolving }
        super.onCreate(savedInstanceState)
        val app = application as WhiteNoiseApplication
        val keyguard = getSystemService(KeyguardManager::class.java)
        lifecycleScope.launch {
            startActivity(widgetTapIntent(this@ConversationWidgetTapActivity, intent, keyguard) { app.started() })
            resolving = false
            finish()
        }
    }
}

/**
 * The app state a tap validates against. A cold process starts the same bootstrap the main screen would, and the
 * tap waits a bounded time for it, so a tap made before the app was running still reaches its chat.
 */
private suspend fun WhiteNoiseApplication.started(): WhiteNoiseAppState =
    initializedAppState() ?: appState.also { state -> withTimeoutOrNull(WIDGET_READ_TIMEOUT_MS) { state.bootstrap() } }
