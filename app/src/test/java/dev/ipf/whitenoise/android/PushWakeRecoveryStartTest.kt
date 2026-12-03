package dev.ipf.whitenoise.android

import android.app.Activity
import android.app.Application
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.IBinder
import android.os.Looper
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.notifications.NotificationToneProvider
import dev.ipf.whitenoise.android.widget.ConversationWidgetConfigureActivity
import dev.ipf.whitenoise.android.widget.ConversationWidgetTapActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * When a process start runs the interrupted push-wake check, which opens the Keystore-backed push store. A plain
 * Application stands in for the app's own, so the only start attached is the one each test counts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class PushWakeRecoveryStartTest {
    @get:Rule
    val fileProviderCache = FileProviderStrategyCacheRule()

    private val application = ApplicationProvider.getApplicationContext<Application>()
    private var checks = 0
    private val start = PushWakeRecoveryStart { checks++ }

    /** Drops this test's registration, so later factory and provider reports cannot reach its counter. */
    @After
    fun detach() = start.detachFrom(application)

    /** Android delivers a launch only after the Application has started, however long that takes. */
    @Test
    fun aLaunchDeliveredAfterTheApplicationStartedWaitsForItsFirstFrame() {
        start.attach(application)
        finishApplicationStart()
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.HOURS)
        assertEquals("nothing says what started the process yet, and waiting must not decide it", 0, checks)

        start.onActivityCreated(MainActivity(), null)
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.HOURS)
        assertEquals("a slow first frame must not open the store", 0, checks)

        start.recover()
        assertEquals(1, checks)
    }

    /** A push or a worker starts the process through a service, which Android creates through the manifest factory. */
    @Test
    fun aServiceStartChecksAtOnce() {
        start.attach(application)
        finishApplicationStart()

        val service = Robolectric.buildService(ProbeService::class.java).get()

        assertTrue("the factory must still create the service it was asked for", service is ProbeService)
        assertEquals(1, checks)
    }

    /** A broadcast starts the process through a manifest receiver, which has no first frame to wait for either. */
    @Test
    fun aReceiverStartChecksAtOnce() {
        start.attach(application)
        finishApplicationStart()

        val receiver = createReceiverAsAndroidDoes()

        assertTrue("the factory must still create the receiver it was asked for", receiver is ProbeReceiver)
        assertEquals(1, checks)
    }

    /**
     * Any app can ask the exported tone provider, and a request can start the process and create nothing in it, so
     * every operation the provider implements checks, the ones it refuses included.
     */
    @Test
    fun everyRequestToTheToneProviderChecks() {
        val authority = "${application.packageName}.notification-tones"
        val tones = Robolectric.setupContentProvider(NotificationToneProvider::class.java, authority)
        val uri = Uri.parse("content://$authority/unknown")
        val requests =
            mapOf<String, () -> Unit>(
                "canonicalize" to { tones.canonicalize(uri) },
                "uncanonicalize" to { tones.uncanonicalize(uri) },
                "getType" to { tones.getType(uri) },
                "openAssetFile for reading" to { tones.openAssetFile(uri, "r") },
                "openAssetFile for writing" to { tones.openAssetFile(uri, "w") },
                "query" to { tones.query(uri, null, null, null, null) },
                "insert" to { tones.insert(uri, null) },
                "update" to { tones.update(uri, null, null, null) },
                "delete" to { tones.delete(uri, null, null) },
            )

        requests.forEach { (name, request) -> assertEquals(name, 1, checksAfter(request)) }
    }

    /**
     * A URI grant outlives the process, so another app asking for a shared file can start it with nothing else.
     * Every operation the library provider implements checks, and the provider still answers as the library does.
     */
    @Test
    fun everyRequestToTheFileProviderChecks() {
        val authority = "${application.packageName}.fileprovider"
        val declared = application.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA)
        assertEquals("the manifest must name the provider that reports", REPORTING_FILE_PROVIDER, declared?.name)
        val files = Robolectric.buildContentProvider(WhiteNoiseFileProvider::class.java).create(declared).get()
        val shared = File(application.cacheDir, "shared_media/note.txt").apply { parentFile?.mkdirs() }
        shared.writeText("shared")
        val uri = FileProvider.getUriForFile(application, authority, shared)
        assertEquals("the provider must still answer as the library one does", "text/plain", files.getType(uri))
        finishApplicationStart()
        val requests =
            mapOf<String, () -> Unit>(
                "query" to { files.query(uri, null, null, null, null).close() },
                "getType" to { files.getType(uri) },
                "getTypeAnonymous" to { files.getTypeAnonymous(uri) },
                "openFile" to { files.openFile(uri, "r")?.close() },
                "insert" to { files.insert(uri, ContentValues()) },
                "insert with no values" to { files.insert(uri, null) },
                "update" to { files.update(uri, ContentValues(), null, null) },
                "update with no values" to { files.update(uri, null, null, null) },
                "delete" to { files.delete(uri, null, null) },
            )

        requests.forEach { (name, request) -> assertEquals(name, 1, checksAfter(request)) }
    }

    /** A provider is published before the Application has finished starting, and a waiting reader calls at once. */
    @Test
    fun aProviderReadWhileTheApplicationIsStillStartingChecksOnceItHasStarted() {
        PushWakeRecoveryStart.providerAsked()
        assertEquals(0, checks)

        start.attach(application)
        finishApplicationStart()

        assertEquals(1, checks)
    }

    /** A service, receiver or provider read behind the launching main screen must not open the store early. */
    @Test
    fun aStartWithNoScreenBehindTheMainScreenKeepsWaiting() {
        start.attach(application)
        start.onActivityCreated(MainActivity(), null)

        Robolectric.buildService(ProbeService::class.java)
        createReceiverAsAndroidDoes()
        PushWakeRecoveryStart.providerAsked()
        finishApplicationStart()
        assertEquals(0, checks)

        start.recover()
        assertEquals(1, checks)
    }

    /**
     * A push that starts the process checks at once even when a launch follows it: nothing tells the process that a
     * screen is coming, and a push with no launch behind it would otherwise never check.
     */
    @Test
    fun aStartWithNoScreenHasAlreadyCheckedWhenALaunchFollows() {
        start.attach(application)
        finishApplicationStart()

        Robolectric.buildService(ProbeService::class.java)
        assertEquals(1, checks)

        start.onActivityCreated(MainActivity(), null)
        start.recover()
        assertEquals(1, checks)
    }

    /**
     * A widget tap creates a screen that only hands over to the main screen, and on a cold start it finishes while
     * it is still being created. Its leaving is no sign of a start with no screen, whichever screen goes first.
     */
    @Test
    fun theWidgetTapScreenLeavingReleasesNothing() {
        val tap = ConversationWidgetTapActivity()
        start.attach(application)
        finishApplicationStart()

        start.onActivityCreated(tap, null)
        start.onActivityDestroyed(tap)
        assertEquals("the main screen is still to come", 0, checks)

        start.onActivityCreated(MainActivity(), null)
        start.onActivityStopped(tap)
        assertEquals("only the main screen leaving releases its hold", 0, checks)

        start.recover()
        assertEquals(1, checks)
    }

    /** A screen that never leads to the main screen reports no first frame, so leaving is what releases the check. */
    @Test
    fun aScreenOnItsOwnChecksWhenItLeaves() {
        start.attach(application)
        val screen = Robolectric.buildActivity(Activity::class.java).setup()
        assertEquals("a screen is not proof of a start with no screen", 0, checks)

        screen.pause().stop()

        assertEquals(1, checks)
    }

    /** The widget configure screen finishes while it is created when its widget is unknown, and is never stopped. */
    @Test
    fun aScreenThatFinishesWhileItIsCreatedChecks() {
        start.attach(application)
        val screen = Robolectric.buildActivity(ConversationWidgetConfigureActivity::class.java).create()
        assertTrue("an unknown widget must make the screen finish in onCreate", screen.get().isFinishing)
        assertEquals(0, checks)

        screen.destroy()

        assertEquals(1, checks)
    }

    /** A configuration change replaces a screen with one that is still there, so nothing has left. */
    @Test
    fun aScreenReplacedByAConfigurationChangeKeepsWaiting() {
        start.attach(application)
        val screen = Robolectric.buildActivity(Activity::class.java).setup()

        val replacement = screen.recreate()
        assertEquals(0, checks)

        replacement.pause().stop()
        assertEquals(1, checks)
    }

    /** A screen opened over the launching main screen leaves without releasing the main screen's hold. */
    @Test
    fun aScreenLeavingBehindTheMainScreenKeepsWaiting() {
        start.attach(application)
        start.onActivityCreated(MainActivity(), null)

        val screen = Robolectric.buildActivity(Activity::class.java).setup()
        screen.pause().stop().destroy()
        assertEquals(0, checks)

        start.recover()
        assertEquals(1, checks)
    }

    /** A main screen that is stopped before it draws still gets its interrupted wake looked at. */
    @Test
    fun aMainScreenThatStopsBeforeItsFirstFrameStillChecks() {
        val mainScreen = MainActivity()
        start.attach(application)
        start.onActivityCreated(mainScreen, null)

        start.onActivityStopped(mainScreen)

        assertEquals(1, checks)
    }

    /** A main screen that finishes while it is being created is destroyed without ever being stopped. */
    @Test
    fun aMainScreenDestroyedBeforeItsFirstFrameStillChecks() {
        val mainScreen = MainActivity()
        start.attach(application)
        start.onActivityCreated(mainScreen, null)

        start.onActivityDestroyed(mainScreen)

        assertEquals(1, checks)
    }

    /** Every later signal after the first check is a no-op for the rest of the process. */
    @Test
    fun theCheckRunsOncePerProcess() {
        val mainScreen = MainActivity()
        start.attach(application)
        start.onActivityCreated(mainScreen, null)

        start.recover()
        start.recover()
        start.onActivityStopped(mainScreen)
        Robolectric.buildService(ProbeService::class.java)
        PushWakeRecoveryStart.providerAsked()
        finishApplicationStart()

        assertEquals(1, checks)
    }

    /** Without the manifest entry Android never asks the factory, and every start with no screen loses its check. */
    @Test
    fun theManifestInstallsTheComponentFactory() {
        assertEquals(WhiteNoiseComponentFactory::class.java.name, application.applicationInfo.appComponentFactory)
    }

    /** Counts the checks that one provider request causes in a process that has created nothing else. */
    private fun checksAfter(request: () -> Unit): Int {
        var count = 0
        val fresh = PushWakeRecoveryStart { count++ }
        fresh.attach(application)
        runCatching(request)
        finishApplicationStart()
        fresh.detachFrom(application)
        return count
    }

    /** Runs everything the main thread has queued, as it does once `Application.onCreate` has returned. */
    private fun finishApplicationStart() = shadowOf(Looper.getMainLooper()).idle()

    /** Creates a receiver by name through the app's factory, the call Android makes to deliver a broadcast. */
    private fun createReceiverAsAndroidDoes(): BroadcastReceiver =
        WhiteNoiseComponentFactory().instantiateReceiver(javaClass.classLoader!!, ProbeReceiver::class.java.name, null)

    private companion object {
        val REPORTING_FILE_PROVIDER: String = WhiteNoiseFileProvider::class.java.name
    }

    /** A service the factory can create by name. */
    class ProbeService : Service() {
        /** Never bound: the test only creates it. */
        override fun onBind(intent: Intent?): IBinder? = null
    }

    /** A receiver the factory can create by name. */
    class ProbeReceiver : BroadcastReceiver() {
        /** Never delivered to: the test only creates it. */
        override fun onReceive(
            context: Context,
            intent: Intent,
        ) = Unit
    }
}
