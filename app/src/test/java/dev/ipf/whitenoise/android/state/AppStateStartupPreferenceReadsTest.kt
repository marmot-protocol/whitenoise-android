package dev.ipf.whitenoise.android.state

import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.IBinder
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.audio.DictationDiagnostics
import dev.ipf.whitenoise.android.audio.nonLeakingStorageContext
import dev.ipf.whitenoise.android.diagnostics.DmCreationDiagnostics
import dev.ipf.whitenoise.android.diagnostics.DmCreationInteraction
import dev.ipf.whitenoise.android.diagnostics.DmCreationPhase
import dev.ipf.whitenoise.android.diagnostics.PerformanceDiagnostics
import dev.ipf.whitenoise.android.diagnostics.PerformanceOperation
import dev.ipf.whitenoise.android.diagnostics.PerformancePhase
import dev.ipf.whitenoise.android.diagnostics.finished
import dev.ipf.whitenoise.android.diagnostics.resetPerformanceDiagnosticsForTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Which preference files building the app state opens and reads. `MainActivity.onCreate` builds it on the main thread
 * before the first frame. Opening a file there starts a thread to load it, and the first read waits for that load.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppStateStartupPreferenceReadsTest {
    @get:Rule val tempFolder = TemporaryFolder()

    /** Hands out preference files and tracks main-thread directory probes during startup construction. */
    private class RecordingContext(
        base: Context,
        private val filesDirOverride: File? = null,
        private val noBackupFilesDirOverride: File? = null,
    ) : ContextWrapper(base) {
        private val builder = Thread.currentThread()
        val openers = linkedMapOf<String, String>()
        val readers = linkedMapOf<String, String>()
        val filesDirCallThreads = CopyOnWriteArrayList<Thread>()
        val noBackupFilesDirCallThreads = CopyOnWriteArrayList<Thread>()

        /** Keeps holders that ask for the application context on this recorder. */
        override fun getApplicationContext(): Context = this

        /** Records the calling thread whenever `filesDir` is resolved. */
        override fun getFilesDir(): File {
            filesDirCallThreads += Thread.currentThread()
            return filesDirOverride ?: super.getFilesDir()
        }

        /** Records the calling thread whenever `noBackupFilesDir` is resolved. */
        override fun getNoBackupFilesDir(): File {
            noBackupFilesDirCallThreads += Thread.currentThread()
            return noBackupFilesDirOverride ?: super.getNoBackupFilesDir()
        }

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
        val state =
            WhiteNoiseAppState(
                context,
                DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = null,
            )
        assertFalse(lazyFieldInitialized(state, "publicJpegPreviewPreferences\$delegate"))
        assertFalse(lazyFieldInitialized(state, "remoteGiphyAutoLoadPreferences\$delegate"))
        assertFalse(lazyFieldInitialized(state, "conversationDictationPreferences\$delegate"))
        assertFalse(lazyFieldInitialized(state, "localGroupDeleteCleanupJournal\$delegate"))
        context.noBackupFilesDirCallThreads.clear()
        state.schedulePendingLocalGroupDeleteCleanup()
        shadowOf(Looper.getMainLooper()).idle()
        val mainThread = Thread.currentThread()
        assertTrue(
            "cleanup scheduling must actually run its journal probe off-main",
            awaitCondition { context.noBackupFilesDirCallThreads.any { it !== mainThread } },
        )
        val unexpected = context.openers.filterKeys { it !in FIRST_SCREEN_FILES + OPENED_UNREAD_FILES }
        assertEquals("opened on the main thread before the first frame", emptyMap<String, String>(), unexpected)
        assertEquals(FIRST_SCREEN_FILES, context.readers.keys.toSet())
        assertEquals(FIRST_SCREEN_FILES + OPENED_UNREAD_FILES, context.openers.keys.toSet())
        assertTrue(
            "cleanup scheduling must not resolve noBackupFilesDir on main",
            context.noBackupFilesDirCallThreads.none { it === mainThread },
        )
        // Values remain identical on first access after lazy initialization.
        assertFalse(state.publicJpegPreviewPreferences.enabled("alice"))
        assertTrue(state.conversationDictationPreferences.current().pauseOtherAudio)
    }

    /** Diagnostics attach/bind defer directory resolution off-main until first use, while still recording (#5663). */
    @Test
    fun diagnosticsAttachAndBindDeferFileSystemAccessOffMainUntilFirstUse() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val mainThread = Thread.currentThread()
        val context = recordingTempContext(app)
        resetPerformanceDiagnosticsForTest()
        try {
            DictationDiagnostics.attach(context)
            DmCreationDiagnostics.attach(context)
            PerformanceDiagnostics.bind(context)
            assertTrue("attach/bind must not read filesDir", context.filesDirCallThreads.isEmpty())
            assertTrue("attach/bind must not read noBackupFilesDir", context.noBackupFilesDirCallThreads.isEmpty())
            assertTrue("attach/bind must not open SharedPreferences", context.openers.isEmpty())

            DictationDiagnostics.setEnabled(true)
            DmCreationDiagnostics.setEnabled(true)
            val perfStatus = PerformanceDiagnostics.start()
            assertEquals(BuildConfig.ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS, perfStatus.available)
            assertTrue(
                "enabling must not read filesDir on main",
                context.filesDirCallThreads.none { it === mainThread },
            )
            assertTrue(
                "enabling must not read noBackupFilesDir on main",
                context.noBackupFilesDirCallThreads.none { it === mainThread },
            )

            DictationDiagnostics.record("event=session_started session=1")
            DmCreationInteraction().nextAttempt().finished(DmCreationPhase.CREATE, accepted = true)
            val trace = PerformanceDiagnostics.begin(PerformanceOperation.TEXT_SEND)
            PerformanceDiagnostics.record(trace, PerformancePhase.ACCEPTED, elapsedMs = 2L)

            assertTrue(DictationDiagnostics.snapshot().keys.any { it.endsWith(".jsonl") })
            assertTrue(DmCreationDiagnostics.snapshot().keys.any { it.endsWith(".jsonl") })
            val perfBytes = PerformanceDiagnostics.storedLogForExport()
            if (perfStatus.available) {
                assertNotNull(perfBytes)
                assertTrue(perfBytes!!.decodeToString().contains("op=text_send"))
                assertTrue("filesDir must resolve off main", context.filesDirCallThreads.isNotEmpty())
            } else {
                assertEquals(null, perfBytes)
            }
            assertTrue("filesDir must never resolve on main", context.filesDirCallThreads.none { it === mainThread })
            assertTrue("noBackupFilesDir must resolve off main", context.noBackupFilesDirCallThreads.isNotEmpty())
            assertTrue(
                "noBackupFilesDir must never resolve on main",
                context.noBackupFilesDirCallThreads.none { it === mainThread },
            )
        } finally {
            restoreDefaultDiagnostics(app)
        }
    }

    /** Events recorded before [PerformanceDiagnostics.bind] replay to disk off-main once bound (#5663). */
    @Test
    fun performanceDiagnosticsPreBindEventsReplayOffMainOnceBound() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val mainThread = Thread.currentThread()
        val context = recordingTempContext(app)
        resetPerformanceDiagnosticsForTest()
        try {
            val status = PerformanceDiagnostics.start()
            assertEquals(BuildConfig.ENABLE_LOCAL_PERFORMANCE_DIAGNOSTICS, status.available)
            val trace = PerformanceDiagnostics.begin(PerformanceOperation.APP_START)
            PerformanceDiagnostics.record(trace, PerformancePhase.ACCEPTED, elapsedMs = 1L)
            PerformanceDiagnostics.bind(context)
            assertTrue(
                "bind with active session must not read filesDir on main",
                context.filesDirCallThreads.none { it === mainThread },
            )
            val exported = PerformanceDiagnostics.storedLogForExport()
            if (status.available) {
                assertNotNull(exported)
                assertTrue(exported!!.decodeToString().contains("op=app_start"))
                assertTrue(context.filesDirCallThreads.isNotEmpty())
            } else {
                assertEquals(null, exported)
            }
        } finally {
            restoreDefaultDiagnostics(app)
        }
    }

    /** Disabled post-restart export and unstarted wipes still handle retained disk files (#5663, #5398). */
    @Test
    fun disabledPriorSessionExportAndUnstartedWipeWorkOffMain() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val mainThread = Thread.currentThread()
        val filesRoot = tempFolder.newFolder()
        val noBackupRoot = tempFolder.newFolder()
        seedPriorDiagnosticLogs(filesRoot, noBackupRoot)
        val context = RecordingContext(app, filesDirOverride = filesRoot, noBackupFilesDirOverride = noBackupRoot)
        resetPerformanceDiagnosticsForTest()
        try {
            DictationDiagnostics.attach(context)
            DmCreationDiagnostics.attach(context)
            PerformanceDiagnostics.bind(context)
            assertTrue(context.filesDirCallThreads.isEmpty())
            assertTrue(context.noBackupFilesDirCallThreads.isEmpty())

            assertTrue(DictationDiagnostics.snapshot().keys.any { it.endsWith(".jsonl") })
            assertTrue(DmCreationDiagnostics.snapshot().keys.any { it.endsWith(".jsonl") })
            assertNotNull(PerformanceDiagnostics.storedLogForExport())
            assertTrue(context.filesDirCallThreads.none { it === mainThread })
            assertTrue(context.noBackupFilesDirCallThreads.none { it === mainThread })

            // Unstarted wipe removes directories directly without initializing lazy recorders (#5398).
            seedPriorDiagnosticLogs(filesRoot, noBackupRoot)
            DictationDiagnostics.attach(context)
            DmCreationDiagnostics.attach(context)
            resetPerformanceDiagnosticsForTest()
            PerformanceDiagnostics.bind(context)
            assertTrue(DictationDiagnostics.wipe(noBackupRoot))
            assertTrue(DmCreationDiagnostics.wipe(noBackupRoot))
            assertTrue(PerformanceDiagnostics.clearStoredLog(wipeFilesDir = filesRoot))
            assertFalse(File(noBackupRoot, "dictation-diagnostics").exists())
            assertFalse(File(noBackupRoot, "dm-create-diagnostics").exists())
            assertFalse(File(filesRoot, "diagnostics").exists())
        } finally {
            restoreDefaultDiagnostics(app)
        }
    }

    /** Direct Clear on cold disabled diagnostic stores deletes retained files off-main without prior export (#5663). */
    @Test
    fun coldDisabledClearDeletesPriorSessionLogsOffMain() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val mainThread = Thread.currentThread()
        val filesRoot = tempFolder.newFolder()
        val noBackupRoot = tempFolder.newFolder()
        val (dictFile, dmFile, perfFile) = seedPriorDiagnosticLogs(filesRoot, noBackupRoot)
        val context = RecordingContext(app, filesDirOverride = filesRoot, noBackupFilesDirOverride = noBackupRoot)
        resetPerformanceDiagnosticsForTest()
        try {
            DictationDiagnostics.attach(context)
            DmCreationDiagnostics.attach(context)
            PerformanceDiagnostics.bind(context)
            assertTrue(context.filesDirCallThreads.isEmpty())
            assertTrue(context.noBackupFilesDirCallThreads.isEmpty())

            assertTrue(DictationDiagnostics.clear())
            assertTrue(DmCreationDiagnostics.clear())
            assertTrue(PerformanceDiagnostics.clearStoredLog())
            assertFalse("cold dictation clear must delete prior-session file", dictFile.exists())
            assertFalse("cold dm-creation clear must delete prior-session file", dmFile.exists())
            assertFalse("cold performance clear must delete prior-session log", perfFile.exists())
            assertTrue(context.filesDirCallThreads.isNotEmpty())
            assertTrue(context.noBackupFilesDirCallThreads.isNotEmpty())
            assertTrue(context.filesDirCallThreads.none { it === mainThread })
            assertTrue(context.noBackupFilesDirCallThreads.none { it === mainThread })
        } finally {
            restoreDefaultDiagnostics(app)
        }
    }

    /** Writes prior-session diagnostic files into [filesRoot] and [noBackupRoot], returning their file handles. */
    private fun seedPriorDiagnosticLogs(
        filesRoot: File,
        noBackupRoot: File,
    ): Triple<File, File, File> {
        val now = System.currentTimeMillis()
        val dictFile =
            File(noBackupRoot, "dictation-diagnostics/dictation-current.jsonl").apply {
                parentFile!!.mkdirs()
                writeText("""{"event":"session_started","time_ms":$now}""" + "\n")
            }
        val dmFile =
            File(noBackupRoot, "dm-create-diagnostics/dm-create-current.jsonl").apply {
                parentFile!!.mkdirs()
                writeText("""{"operation":"dm_create_open","time_ms":$now}""" + "\n")
            }
        val perfFile =
            File(filesRoot, "diagnostics/performance-session.log").apply {
                parentFile!!.mkdirs()
                writeText("schema=2 op=app_start phase=accepted\n")
            }
        return Triple(dictFile, dmFile, perfFile)
    }

    /** Self-returning wrappers around Activities or Services unwrap to the Application context (#5663). */
    @Test
    fun nonLeakingStorageContextUnwrapsSelfReturningActivityAndServiceWrappers() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val activity = Robolectric.buildActivity(Activity::class.java).get()
        val service = Robolectric.buildService(TestStorageService::class.java).get()
        val wrappedActivity =
            object : ContextWrapper(activity) {
                /** Returns this wrapper to simulate a self-returning context wrapper around an Activity. */
                override fun getApplicationContext(): Context = this
            }
        val wrappedService =
            object : ContextWrapper(service) {
                /** Returns this wrapper to simulate a self-returning context wrapper around a Service. */
                override fun getApplicationContext(): Context = this
            }
        val plainWrapper = RecordingContext(app)

        assertSame(app, nonLeakingStorageContext(wrappedActivity))
        assertSame(app, nonLeakingStorageContext(wrappedService))
        assertSame(plainWrapper, nonLeakingStorageContext(plainWrapper))
    }

    /** Minimal Service host used to verify Activity/Service context unwrapping without leaking. */
    private class TestStorageService : Service() {
        /** Returns null because this test service is never bound. */
        override fun onBind(intent: Intent?): IBinder? = null
    }

    /** Polls [predicate] up to [timeoutMs] so background IO assertions are deterministic without fixed sleeps. */
    private fun awaitCondition(
        timeoutMs: Long = 5_000L,
        predicate: () -> Boolean,
    ): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!predicate()) {
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(10L)
        }
        return true
    }

    /** Creates an isolated recording context backed by temporary files and no-backup directories. */
    private fun recordingTempContext(app: Context): RecordingContext =
        RecordingContext(
            base = app,
            filesDirOverride = tempFolder.newFolder(),
            noBackupFilesDirOverride = tempFolder.newFolder(),
        )

    /** Restores process-wide diagnostics singletons back onto the application context after a test. */
    private fun restoreDefaultDiagnostics(app: Context) {
        DictationDiagnostics.attach(app)
        DmCreationDiagnostics.attach(app)
        resetPerformanceDiagnosticsForTest()
        PerformanceDiagnostics.bind(app)
    }

    /** Inspects a Kotlin `by lazy` backing field without forcing lazy initialization. */
    private fun lazyFieldInitialized(
        target: Any,
        fieldName: String,
    ): Boolean {
        val field = target.javaClass.getDeclaredField(fieldName).apply { isAccessible = true }
        return (field.get(target) as Lazy<*>).isInitialized()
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
