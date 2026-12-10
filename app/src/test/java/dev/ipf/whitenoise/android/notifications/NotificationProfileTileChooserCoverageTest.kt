package dev.ipf.whitenoise.android.notifications

import android.app.Dialog
import android.app.PendingIntent
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.audio.awaitCondition
import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.CustomEmojiStore
import dev.ipf.whitenoise.android.ui.customEmojiDomain
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowTileService
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * The Quick Settings chooser fixes its labels when it opens, so a tap during a cold start waits for the device's
 * own emoji before showing profile names (#4371). The decision to show them is made again after that wait.
 * The device emoji scan is held on its worker thread until [awaitCatalog] releases it, so every tap below is still
 * waiting on the catalog. A quick scan could otherwise finish before the load suspends and open the chooser inside
 * the tap itself.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NotificationProfileTileChooserCoverageTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val systemUiCalls = CopyOnWriteArrayList<Pair<String, Array<Any?>?>>()
    private lateinit var controller: ServiceController<NotificationProfileTileService>
    private val scanGate = CountDownLatch(1)

    @Before
    fun setUp() {
        val directory = context.filesDir.resolve(CustomEmojiStore.DIRECTORY).apply { mkdirs() }
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        directory.resolve("office_parrot.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        appPreferences().edit().putString(WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY, "account-a").commit()
        assertTrue(NotificationProfilePreferences.forContext(context).save(testProfile("work", name = AUTHORED)))
        holdEmojiScan(directory)
        controller = Robolectric.buildService(NotificationProfileTileService::class.java).create()
        TileService::class.java.getDeclaredField("mService").apply { isAccessible = true }.set(
            controller.get(),
            systemUi(),
        )
        // A cold process: the tile has not read the device's emoji yet.
        assertEquals(AUTHORED, context.emojiPlainText(AUTHORED))
    }

    @After
    fun releaseEmojiScan() {
        scanGate.countDown()
    }

    /** The first chooser shown after the tap already reads the custom emoji as its name. */
    @Test
    fun firstChooserShowsTheReadableName() {
        controller.get().onClick()
        assertNull("Shown before the device's emoji loaded", ShadowAlertDialog.getLatestAlertDialog())

        awaitCatalog()
        val labels =
            ShadowAlertDialog
                .getLatestAlertDialog()
                .let { checkNotNull(shadowOf(it).items) }
                .map(CharSequence::toString)
        assertTrue(labels.toString(), READABLE in labels)
        assertTrue(labels.toString(), labels.none { ":office_parrot:" in it })
        assertEquals(listOf("onShowDialog"), systemUiCalls.map { it.first })
    }

    /** Signing out while the catalog loads leaves the pending chooser closed. */
    @Test
    fun signOutDuringTheLoadRevealsNoProfileNames() {
        controller.get().onClick()
        appPreferences().edit().remove(WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY).commit()

        awaitCatalog()
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(emptyList<String>(), systemUiCalls.map { it.first })
    }

    /** App Lock turned on while the catalog loads sends the tap to the app's lock instead of the chooser. */
    @Test
    fun appLockDuringTheLoadOpensTheAppInstead() {
        controller.get().onClick()
        appPreferences().edit().putBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, true).commit()

        awaitCatalog()
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        val opened = systemUiCalls.single { it.first == "startActivity" }.second!![1] as PendingIntent
        assertEquals(NotificationProfileTileRoute.ACTION_OPEN, shadowOf(opened).savedIntent.action)
    }

    /** Closing Quick Settings while the catalog loads drops the tap; nothing opens over the next screen. */
    @Test
    fun closingQuickSettingsDuringTheLoadOpensNothing() {
        controller.get().onClick()
        controller.get().onStopListening()

        // The tile listener loads again on the main thread, after the dropped tap releases the catalog.
        CoroutineScope(Dispatchers.Main.immediate).launch { context.prepareEmojiLabels(listOf(AUTHORED)) }
        awaitCatalog()
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(emptyList<String>(), systemUiCalls.map { it.first })
    }

    /** The device locking while the catalog loads shows no profile names on the lock screen. */
    @Test
    fun deviceLockDuringTheLoadOpensNothing() {
        controller.get().onClick()
        Shadow.extract<ShadowTileService>(controller.get()).setLocked(true)

        awaitCatalog()
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        assertEquals(emptyList<String>(), systemUiCalls.map { it.first })
    }

    /** Quick Settings closing as the load ends, before the tile hears it stopped, drops the tap without a crash. */
    @Test
    @Config(shadows = [RevokedTokenTileService::class])
    fun quickSettingsClosingAsTheLoadEndsDropsTheTap() {
        val crashes = CopyOnWriteArrayList<Throwable>()
        val thread = Thread.currentThread()
        val previous = thread.uncaughtExceptionHandler
        thread.setUncaughtExceptionHandler { _, error -> crashes += error }
        RevokedTokenTileService.rejected = 0
        try {
            controller.get().onClick()
            awaitCatalog()
        } finally {
            thread.uncaughtExceptionHandler = previous
        }
        assertEquals(1, RevokedTokenTileService.rejected)
        assertEquals(emptyList<Throwable>(), crashes)
        assertNull(ShadowAlertDialog.getLatestAlertDialog())
        assertTrue(systemUiCalls.none { it.first == "onShowDialog" })
    }

    /** A tap from the lock screen opens the chooser even when the unlock callback runs before the keyguard is gone. */
    @Test
    @Config(shadows = [KeyguardLeavingTileService::class])
    fun unlockCallbackBeforeTheKeyguardLeavesOpensTheChooser() {
        controller.get().onClick()

        awaitCatalog()
        val labels =
            ShadowAlertDialog
                .getLatestAlertDialog()
                .let { checkNotNull(shadowOf(it).items) }
                .map(CharSequence::toString)
        assertTrue(labels.toString(), READABLE in labels)
        assertEquals(listOf("onShowDialog"), systemUiCalls.map { it.first })
    }

    /** When the device is locked, the tile subtitle redacts the user-defined profile name even without App Lock. */
    @Test
    fun lockedDeviceRedactsProfileNameFromTileSubtitleWithoutAppLock() {
        assertTrue(NotificationProfilePreferences.forContext(context).turnOn("work", null))
        appPreferences().edit().putBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, false).commit()
        val shadowService = Shadow.extract<ShadowTileService>(controller.get())
        val tile = checkNotNull(controller.get().qsTile)

        shadowService.setLocked(true)
        controller.get().onStartListening()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Tile.STATE_ACTIVE, tile.state)
        assertEquals(context.getString(R.string.notification_profile_on), tile.subtitle?.toString())
        assertTrue(tile.subtitle?.toString()?.contains("Work") != true)

        controller.get().onStopListening()
        shadowService.setLocked(false)
        controller.get().onStartListening()
        awaitCatalog()
        assertEquals(Tile.STATE_ACTIVE, tile.state)
        assertEquals(READABLE, tile.subtitle?.toString())
    }

    /** Releases the held emoji scan, lets its result reach the main thread, then runs everything it scheduled. */
    private fun awaitCatalog() {
        scanGate.countDown()
        awaitCondition {
            shadowOf(Looper.getMainLooper()).idle()
            context.emojiPlainText(AUTHORED) == READABLE
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(READABLE, context.emojiPlainText(AUTHORED))
    }

    /** Gives the app an emoji store whose scan waits on [scanGate] before it reads the device's own emoji. */
    private fun holdEmojiScan(directory: File) {
        val app = context as WhiteNoiseApplication
        val held =
            CustomEmojiStore(directory) {
                scanGate.awaitSignal("Emoji scan was never released")
                customEmojiDomain(app)
            }
        WhiteNoiseApplication::class.java.getDeclaredField("customEmojiStore\$delegate").apply {
            isAccessible = true
            set(app, lazyOf(held))
        }
    }

    private fun appPreferences() = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)

    /** Stands in for System UI's tile binder, recording what the tile asks it to do. */
    private fun systemUi(): Any {
        val type = Class.forName("android.service.quicksettings.IQSService")
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, arguments ->
            systemUiCalls += method.name to arguments
            if (method.returnType == Boolean::class.javaPrimitiveType) false else null
        }
    }

    /** System UI running the unlock callback while the keyguard is still going away. */
    @Implements(TileService::class)
    class KeyguardLeavingTileService {
        private val keyguardShowing = true

        @Implementation
        fun isLocked(): Boolean = keyguardShowing

        @Implementation
        fun unlockAndRun(runnable: Runnable?) {
            runnable?.run()
        }
    }

    /** Quick Settings closed before the chooser window was added, so Android rejects its token. */
    @Implements(TileService::class)
    class RevokedTokenTileService {
        @Implementation
        fun showDialog(dialog: Dialog) {
            rejected++
            throw WindowManager.BadTokenException("Unable to add window $dialog -- token is not valid")
        }

        companion object {
            var rejected = 0
        }
    }

    private companion object {
        const val AUTHORED = "Work :office_parrot:"
        const val READABLE = "Work office parrot"
    }
}
