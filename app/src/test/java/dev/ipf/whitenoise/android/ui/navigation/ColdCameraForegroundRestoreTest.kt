package dev.ipf.whitenoise.android.ui.navigation

import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.conversation.media.CameraOutputs
import dev.ipf.whitenoise.android.ui.conversation.media.CaptureConversationMedia
import dev.ipf.whitenoise.android.ui.conversation.media.ConversationCameraActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = ColdCameraRestoreTestApplication::class)
class ColdCameraForegroundRestoreTest {
    /** Returning from a camera restored before AppState exists runs Main's App Lock foreground decision. */
    @Test
    fun mainEvaluatesAppLockWhenTheRestoredCameraStartedFirst() {
        val application = ApplicationProvider.getApplicationContext<ColdCameraRestoreTestApplication>()
        val outputs = CameraOutputs(Uri.parse("file:///test-photo.jpg"), Uri.parse("file:///test-video.mp4"))
        val launch = CaptureConversationMedia().createIntent(application, outputs)
        val bootstrap = CompletableDeferred<Unit>()
        val camera = Robolectric.buildActivity(ConversationCameraActivity::class.java, launch).create().start()
        try {
            assertTrue(application.hasStartedAppActivity)
            assertNull(application.initializedAppState())
            val state = ReturnFixture().appState
            runBlocking { state.accountSession.bootstrapAttempts.currentOrStart { bootstrap } }
            application.fixtureState = state
            assertFalse(state.appLock.foregroundWorkAllowed)

            val mainLaunch = Intent(application, MainActivity::class.java)
            val main = Robolectric.buildActivity(MainActivity::class.java, mainLaunch)
            main.create().start()
            try {
                assertTrue(state.appInForeground)
                assertTrue(
                    "Main delivered the foreground event to App Lock before onResume",
                    state.appLock.foregroundWorkAllowed,
                )
            } finally {
                main.stop().destroy()
                application.mainShellProcessState.release()
            }
        } finally {
            bootstrap.complete(Unit)
            camera.stop().destroy()
        }
    }
}

/** Retains real activity callbacks and supplies native fixture state only when Main is about to start. */
class ColdCameraRestoreTestApplication : WhiteNoiseApplication() {
    internal var fixtureState: WhiteNoiseAppState? = null
    override val appState: WhiteNoiseAppState get() = checkNotNull(fixtureState)

    override fun onCreate() {
        dev.ipf.whitenoise.android.media.sandbox
            .installLocalStoreTestKeys()
        super.onCreate()
    }
}
