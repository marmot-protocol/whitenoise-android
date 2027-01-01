package dev.ipf.whitenoise.android

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import java.io.InputStream
import kotlin.concurrent.thread

/** Final names of the Baseline Profile's classes, one per line. Written by `gradle/screen-classes.gradle`. */
private const val SCREEN_CLASSES_ASSET = "screen-classes.txt"

/**
 * Loads the classes of the common screens in the background once per process, so that the first chat, search or
 * settings screen does not load them on Main while it is drawn. A missing list or class costs only that benefit.
 */
internal class ScreenClassPreloader(
    private val readNames: () -> List<String>,
    private val load: (String) -> Unit,
    private val launch: (work: () -> Unit) -> Unit,
) {
    private var started = false

    @Volatile private var stopped = false

    /**
     * Starts with the first start of the main or camera activity. Leaving the app after that stops the work for good,
     * even if the user returns while one class is still loading. A rotation does not stop it.
     */
    fun onForegroundChanged(
        foreground: Boolean,
        changingConfigurations: Boolean,
    ) {
        if (started && !foreground && !changingConfigurations) stopped = true
        if (!foreground || started) return
        started = true
        // Starting a thread can fail when memory is short. The app must open anyway.
        runCatching { launch(::loadAll) }
    }

    /** Loads the classes one by one until the list ends or the work is stopped. */
    private fun loadAll() {
        val names = if (stopped) emptyList() else runCatching(readNames).getOrDefault(emptyList())
        for (name in names) {
            if (stopped) break
            // Without memory, more classes only make it worse. Any other failure concerns only this class.
            if (runCatching { load(name) }.exceptionOrNull() is VirtualMachineError) stopped = true
        }
    }
}

/**
 * Reads the packaged list on a background-priority thread. Without R8 there is no list, and the thread just ends.
 * Low-RAM devices start no thread.
 */
@Suppress("MissingUseCall") // The reader of the stream closes it.
internal fun screenClassPreloader(
    context: Context,
    lowerPriority: () -> Unit = { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) },
    openList: () -> InputStream = { context.assets.open(SCREEN_CLASSES_ASSET) },
) = ScreenClassPreloader(
    readNames = { openList().bufferedReader().use { it.readLines() } },
    // Initializing completes the work that Main would do. The list has no class with code to run for it.
    load = { name -> Class.forName(name, true, context.classLoader) },
    launch = { work ->
        if (context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == false) {
            thread(name = "wn-screen-classes") {
                // At normal priority the work would compete with the first screen, so it is skipped instead.
                if (runCatching(lowerPriority).isSuccess) work()
            }
        }
    },
)
