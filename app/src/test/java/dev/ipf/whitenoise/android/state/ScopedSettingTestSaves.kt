package dev.ipf.whitenoise.android.state

import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

private const val SAVE_TIMEOUT_SECONDS = 10L

/**
 * Saves [value] for [key] at [at] from a test running on the main thread. A host setting saved just before, such as
 * the theme, holds the shared commit lock until it resumes on Main, so blocking Main on this save would deadlock.
 * The save runs off Main instead while the main looper keeps running.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun <T : Any> WhiteNoiseAppState.saveSettingOnMain(
    key: SettingKey<T>,
    at: SettingScope,
    value: T?,
) {
    val save = CoroutineScope(Dispatchers.IO).async { saveSetting(key, at, value) }
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(SAVE_TIMEOUT_SECONDS)
    try {
        while (!save.isCompleted && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(2)
        }
        check(save.isCompleted) { "saving ${key.id} at $at did not finish" }
        save.getCompleted().getOrThrow()
    } finally {
        save.cancel()
    }
}
