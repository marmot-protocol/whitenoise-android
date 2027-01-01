package dev.ipf.whitenoise.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Keeps actual Android entry points tied to the owner whose handoff and promotion behavior is tested. */
class AppForegroundOwnershipCoverageTest {
    /** Closing Main behind the camera cannot bypass the application's last-activity edge. */
    @Test
    fun applicationOwnsAppVisibilityForTheMainAndCameraActivities() {
        val application = source("WhiteNoiseApplication.kt")
        val activity = source("MainActivity.kt")
        val owner = application.propertyInitializerCall("foregroundActivities")
        assertTrue("registerActivityLifecycleCallbacks(foregroundActivities)" in application.functionBody("onCreate"))
        assertTrue("it is MainActivity || it is ConversationCameraActivity" in owner)
        assertTrue("state.setAppInForeground(" in owner)
        assertTrue("VoicePlaybackController.appVisible.value = foreground" in owner)
        assertTrue("hostsConversation = { it is MainActivity }" in owner)
        assertTrue("initializedAppState()?.setConversationHostVisible(visible)" in owner)
        assertFalse("setAppInForeground(" in activity.functionBody("onStop"))
    }

    /** Without this call no screen class is prepared, and every other test of the preloader still passes. */
    @Test
    fun appVisibilityStartsAndStopsTheScreenClassPreloader() {
        val application = source("WhiteNoiseApplication.kt")
        val owner = application.propertyInitializerCall("foregroundActivities")
        assertTrue("private val screenClassPreloader = screenClassPreloader(this)" in application)
        val change = "screenClassPreloader.onForegroundChanged(foreground, activity.isChangingConfigurations)"
        assertTrue(change in owner)
    }

    /** Main restores an edge lost before AppState exists and makes its lock decision before releasing FLAG_SECURE. */
    @Test
    fun mainReconcilesForegroundBeforeResumingWhenCameraWasRestoredFirst() {
        val activity = source("MainActivity.kt")
        val start = activity.functionBody("onStart")
        val resume = activity.functionBody("onResume")
        val guard = "if (!appState.appInForeground) {"
        val guardStart = start.indexOf(guard)
        assertTrue("Main must recover a foreground edge when AppState is still backgrounded", guardStart >= 0)
        val transition = start.kotlinBlockFrom(guardStart + guard.lastIndex, "Main activity foreground")
        assertTrue("setAppInForeground(foreground = true, dismissRetainedVisibleConversation = false)" in transition)
        assertFalse("appLockBackgroundSecureFlag.releaseUnless(" in start)
        assertTrue("appLockBackgroundSecureFlag.releaseUnless(" in resume)
    }

    /** A task removed before Activity STOP still runs AppState's complete background transition. */
    @Test
    fun taskRemovalPublishesBackgroundBeforeResettingSuppression() {
        val application = source("WhiteNoiseApplication.kt")
        val onTaskRemoved = application.functionBody("onTaskRemoved")
        val clearTracker = onTaskRemoved.indexOf("foregroundActivities.clearRemovedTask()")
        val resetApp = onTaskRemoved.indexOf("appState.onTaskRemoved()")
        assertTrue(clearTracker in 0 until resetApp)
        val owner = application.propertyInitializerCall("foregroundActivities")
        assertTrue("takeUnless { foreground && it.appInForeground }" in owner)
    }

    /** Transfer workers use the started-activity decision before setting foreground and taking a ledger token. */
    @Test
    fun durableTransferForegroundAdmissionUsesTheActivityOwner() {
        val transfer = source("state/AttachmentDownloadWorker.kt").functionBody("runTransfer")
        assertTrue("application.hasStartedAppActivity" in transfer)
        assertTrue("ledger.admitPromotedWorker(" in transfer)
        assertTrue("setForeground(attachmentWorkForegroundInfo(" in transfer)
        assertFalse("ledger.begin(" in transfer)
    }

    /** Reads the production file corresponding to the covered Android entry point. */
    private fun source(file: String): String = appModuleSource("src/main/java/dev/ipf/whitenoise/android/$file")
}
