package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.updateTestAsset
import dev.ipf.whitenoise.android.ui.updateTestFile
import dev.ipf.whitenoise.android.updates.AppSelfUpdateFlow
import dev.ipf.whitenoise.android.updates.AppSelfUpdateState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The update owner keeps a confirmed download running while its window is hidden (#5978). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppUpdatesSelfUpdateWindowTest {
    private val flow = RecordingSelfUpdateFlow()
    private val updates =
        AppUpdates(
            context = ApplicationProvider.getApplicationContext<Context>(),
            selfUpdateEnabled = true,
            host =
                object : AppUpdatesHost {
                    override val appInForeground = true
                    override val notificationScope = CoroutineScope(Dispatchers.Unconfined)
                },
            selfUpdateFlow = flow,
        )

    /** Hiding a running download neither cancels it nor lets the Settings entry start the flow over. */
    @Test fun hiddenDownloadKeepsRunningAndTheUpdateEntryOnlyShowsItAgain() {
        flow.emit(AppSelfUpdateState.Confirming(updateTestAsset()))
        updates.confirmSelfUpdateDownload()
        flow.emit(AppSelfUpdateState.Downloading(updateTestAsset(), 40, 100))

        updates.hideSelfUpdateWindow()
        assertTrue(updates.selfUpdateWindowHidden)
        flow.emit(AppSelfUpdateState.Verifying(updateTestAsset()))
        assertTrue("checks after the download stay hidden", updates.selfUpdateWindowHidden)

        updates.startSelfUpdate("2099.1.2")
        assertFalse(updates.selfUpdateWindowHidden)
        assertEquals(listOf("confirm"), flow.calls)
        assertEquals(AppSelfUpdateState.Verifying(updateTestAsset()), updates.appSelfUpdateState)
    }

    /** Reopening shows only a running download or verification, and reports whether it did. */
    @Test fun reopenRunningShowsOnlyARunningUpdate() {
        flow.emit(AppSelfUpdateState.Confirming(updateTestAsset()))
        assertFalse(updates.reopenRunningSelfUpdate())
        flow.emit(AppSelfUpdateState.Downloading(updateTestAsset(), 40, 100))
        updates.hideSelfUpdateWindow()
        assertTrue(updates.reopenRunningSelfUpdate())
        assertFalse(updates.selfUpdateWindowHidden)
    }

    /** A verified file or a failure shows its window again, so install and errors are never hidden. */
    @Test fun finishedPhasesShowTheWindowAgain() {
        listOf(
            AppSelfUpdateState.Verified(updateTestAsset(), updateTestFile()),
            AppSelfUpdateState.Error(R.string.app_self_update_download_failed, retryable = true),
        ).forEach { finished ->
            flow.emit(AppSelfUpdateState.Downloading(updateTestAsset(), 40, 100))
            updates.hideSelfUpdateWindow()
            flow.emit(finished)
            assertFalse(updates.selfUpdateWindowHidden)
        }
    }

    /** Only running phases can be hidden: a confirmation still needs the person's choice. */
    @Test fun hideIsIgnoredOutsideRunningPhases() {
        flow.emit(AppSelfUpdateState.Confirming(updateTestAsset()))
        updates.hideSelfUpdateWindow()
        assertFalse(updates.selfUpdateWindowHidden)
    }

    /** Cancel stays the one action that stops a hidden download. */
    @Test fun cancelStillStopsAHiddenDownload() {
        flow.emit(AppSelfUpdateState.Downloading(updateTestAsset(), 40, 100))
        updates.hideSelfUpdateWindow()
        updates.cancelSelfUpdate()
        assertEquals(listOf("cancel"), flow.calls)
        assertEquals(AppSelfUpdateState.Idle, updates.appSelfUpdateState)
        assertFalse(updates.selfUpdateWindowHidden)
    }

    /** Records flow calls and lets a test publish phases through the owner's own state callback. */
    private inner class RecordingSelfUpdateFlow : AppSelfUpdateFlow {
        val calls = mutableListOf<String>()
        private var publish: ((AppSelfUpdateState) -> Unit)? = null
        override var state: AppSelfUpdateState = AppSelfUpdateState.Idle

        /** Publishes [next] as the flow would, wiring the owner's callback on first use. */
        fun emit(next: AppSelfUpdateState) {
            if (publish == null) updates.refreshInstallPermission()
            state = next
            publish?.invoke(next)
        }

        /** Records a fresh start, which would reset a running download. */
        override fun start(
            scope: CoroutineScope,
            version: String,
            onStateChanged: (AppSelfUpdateState) -> Unit,
        ) {
            calls += "start"
        }

        /** Records the confirmed download. */
        override fun confirmDownload(
            scope: CoroutineScope,
            onStateChanged: (AppSelfUpdateState) -> Unit,
        ) {
            calls += "confirm"
            publish = onStateChanged
        }

        /** Records a retry. */
        override fun retry(
            scope: CoroutineScope,
            version: String,
            onStateChanged: (AppSelfUpdateState) -> Unit,
        ) {
            calls += "retry"
        }

        /** Records the dismissal and returns to idle like the real flow. */
        override fun dismiss(onStateChanged: (AppSelfUpdateState) -> Unit) {
            calls += "dismiss"
            state = AppSelfUpdateState.Idle
            onStateChanged(AppSelfUpdateState.Idle)
        }

        /** Records the cancel and publishes Idle, as the real flow does. */
        override fun cancel(
            deleteVerifiedApk: Boolean,
            onStateChanged: ((AppSelfUpdateState) -> Unit)?,
        ) {
            calls += "cancel"
            state = AppSelfUpdateState.Idle
            onStateChanged?.invoke(AppSelfUpdateState.Idle)
        }

        /** Captures the owner's state callback without recording a call. */
        override fun refreshInstallPermission(onStateChanged: (AppSelfUpdateState) -> Unit) {
            publish = onStateChanged
        }

        /** Never installs in this test. */
        override fun launchInstall(
            scope: CoroutineScope,
            context: Context,
            onStateChanged: (AppSelfUpdateState) -> Unit,
        ): Boolean = false

        /** Never opens settings in this test. */
        override fun openInstallPermissionSettings(context: Context) = Unit

        /** Never touches files in this test. */
        override fun sweepStaleApks() = Unit
    }
}
