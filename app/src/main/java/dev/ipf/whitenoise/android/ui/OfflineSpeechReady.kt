package dev.ipf.whitenoise.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.ipf.whitenoise.android.audio.offlineSpeechReadyForAttachments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Whether verified Offline Speech to Text can transcribe audio files, refreshed whenever the screen resumes, or null
 * until this screen's first check answers. An earlier screen's answer may predate an install or removal, so it is
 * never reused.
 */
@Composable
internal fun rememberOfflineSpeechReady(): Boolean? {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var refresh by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) refresh++ }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    // Package discovery loads other apps' labels, so it runs off the main thread.
    return produceState<Boolean?>(initialValue = null, context, refresh) {
        value = withContext(Dispatchers.IO) { offlineSpeechReadyForAttachments(context) }
    }.value
}
