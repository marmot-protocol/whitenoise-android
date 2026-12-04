package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * Which preference files building the app state opens and reads. `MainActivity.onCreate` builds it on the main thread
 * before the first frame. Opening a file there starts a thread to load it, and the first read waits for that load.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppStateStartupPreferenceReadsTest {
    /** Hands out preference files that record an open or a read made on the thread that built this context. */
    private class RecordingContext(
        base: Context,
    ) : ContextWrapper(base) {
        private val builder = Thread.currentThread()
        val openers = linkedMapOf<String, String>()
        val readers = linkedMapOf<String, String>()

        /** Keeps holders that ask for the application context on this recorder. */
        override fun getApplicationContext(): Context = this

        /** Wraps the real file so every call that waits for its load is attributed to its first caller. */
        override fun getSharedPreferences(
            name: String,
            mode: Int,
        ): SharedPreferences {
            if (Thread.currentThread() === builder) openers.getOrPut(name, ::firstAppFrames)
            val real = super.getSharedPreferences(name, mode)
            return Proxy.newProxyInstance(
                SharedPreferences::class.java.classLoader,
                arrayOf(SharedPreferences::class.java),
            ) { _, method, arguments ->
                if (Thread.currentThread() === builder && "Listener" !in method.name) {
                    readers.getOrPut(name, ::firstAppFrames)
                }
                try {
                    method.invoke(real, *(arguments ?: emptyArray()))
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
            } as SharedPreferences
        }

        /** Names the app frames behind a call, so a failure says which holder to make load on first use. */
        private fun firstAppFrames(): String =
            Throwable()
                .stackTrace
                .filter { it.className.startsWith("dev.ipf.whitenoise") && "RecordingContext" !in it.className }
                .take(APP_FRAMES)
                .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
    }

    /** Building the app state, and the main-thread work it queues, opens and reads only what the first screen draws. */
    @Test
    fun constructionOpensOnlyTheFilesTheFirstScreenDraws() {
        val context = RecordingContext(ApplicationProvider.getApplicationContext())

        WhiteNoiseAppState(
            context,
            DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = emptyList(),
            activeAccountRef = null,
        )
        shadowOf(Looper.getMainLooper()).idle()

        val unexpected = context.openers.filterKeys { it !in FIRST_SCREEN_FILES + OPENED_UNREAD_FILES }
        assertEquals("opened on the main thread before the first frame", emptyMap<String, String>(), unexpected)
        assertEquals(FIRST_SCREEN_FILES, context.readers.keys.toSet())
        assertEquals(FIRST_SCREEN_FILES + OPENED_UNREAD_FILES, context.openers.keys.toSet())
    }

    private companion object {
        const val APP_FRAMES = 6

        // First-run and swipe state, per-chat mute badges, and the update banner all draw on the chat list.
        val FIRST_SCREEN_FILES = setOf("whitenoise", "whitenoise.chat_mute", "darkmatter_app_updates")

        // Opened but not read while the state is built: the chat list reads its folders once an account is active,
        // and the push store's holder opens its plain safety file, leaving the Keystore-backed store for first use.
        val OPENED_UNREAD_FILES = setOf("whitenoise.chat_folders", "whitenoise.push.safety")
    }
}
