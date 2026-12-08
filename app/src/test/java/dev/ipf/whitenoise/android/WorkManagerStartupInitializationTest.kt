package dev.ipf.whitenoise.android

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.startup.InitializationProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.whitenoise.android.notifications.NotificationAction
import dev.ipf.whitenoise.android.notifications.NotificationActionKind
import dev.ipf.whitenoise.android.notifications.NotificationMarkReadWorker
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@OptIn(ExperimentalCoroutinesApi::class)
class WorkManagerStartupInitializationTest {
    @Test
    fun mergedManifestDoesNotRegisterWorkManagerInitializer() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val provider =
            context.packageManager.getProviderInfo(
                ComponentName(context, InitializationProvider::class.java),
                PackageManager.GET_META_DATA,
            )

        assertFalse(provider.metaData?.containsKey("androidx.work.WorkManagerInitializer") == true)
        assertTrue(provider.metaData?.containsKey("androidx.emoji2.text.EmojiCompatInitializer") == true)
        assertTrue(provider.metaData?.containsKey("androidx.lifecycle.ProcessLifecycleInitializer") == true)
    }

    /** Periodic work and the interrupted push-wake check both wait for the splash handoff on a main-screen launch. */
    @Test
    fun periodicWorkSchedulingStartsAtTheSplashHandoff() {
        val application = appModuleSource("src/main/java/dev/ipf/whitenoise/android/WhiteNoiseApplication.kt")
        val activity = appModuleSource("src/main/java/dev/ipf/whitenoise/android/MainActivity.kt")
        val handoff = activity.substringAfter("private fun holdSplashThroughBootstrap(")
        val postFrame = activity.substringAfter("private fun schedulePeriodicWorkAfterFirstFrame()")

        val onCreate = application.functionBody("onCreate")
        assertFalse(onCreate.contains("ensurePeriodicWorkScheduled()"))
        assertFalse("a launch must wait for its first frame", "PushWakeRecoveryScheduler" in onCreate)
        assertTrue(onCreate.contains("pushWakeRecoveryStart.attach(this)"))
        val recoveryOnIo =
            Regex(
                """PushWakeRecoveryStart\s*\{\s*applicationScope\.launch\(Dispatchers\.IO\)\s*""" +
                    """\{\s*PushWakeRecoveryScheduler\.schedule\(""",
            )
        assertTrue("the push recovery marker check must run on IO", recoveryOnIo.containsMatchIn(application))
        val postFrameWork = application.indexOf("internal fun ensurePeriodicWorkScheduled(")
        val postFrameRecovery = application.indexOf("pushWakeRecoveryStart.recover()")
        assertTrue("the first-frame hook is gone", postFrameWork >= 0)
        assertTrue("the first-frame hook must release the deferred check", postFrameRecovery > postFrameWork)
        assertTrue(
            "a failed periodic enqueue must not gate the check",
            postFrameRecovery < application.indexOf("backgroundWorkSchedulingGate.start {"),
        )
        assertEquals(1, Regex("""PushWakeRecoveryScheduler\.schedule\(""").findAll(application).count())
        assertTrue(handoff.contains("schedulePeriodicWorkAfterFirstFrame()"))
        assertTrue(postFrame.contains("window.decorView.postOnAnimation"))
        assertTrue(postFrame.contains("(application as WhiteNoiseApplication).ensurePeriodicWorkScheduled()"))
    }

    @Test
    fun periodicWorkInitializationCoalescesRepeatedCalls() {
        val gate = BackgroundWorkSchedulingGate()
        val invocations = AtomicInteger()
        val schedule: () -> Unit = { invocations.incrementAndGet() }

        assertTrue(gate.start(schedule))
        assertFalse(gate.start(schedule))

        assertEquals(1, invocations.get())
    }

    @Test
    fun periodicWorkInitializationCanRetryAfterSchedulingFailure() {
        val application = ApplicationProvider.getApplicationContext<WhiteNoiseApplication>()
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)
        val invocations = AtomicInteger()

        application.ensurePeriodicWorkScheduled(scope) {
            invocations.incrementAndGet()
            throw IllegalStateException("enqueue failed")
        }
        scope.advanceUntilIdle()
        application.ensurePeriodicWorkScheduled(scope) {
            invocations.incrementAndGet()
            emptyList()
        }
        scope.advanceUntilIdle()

        assertEquals(2, invocations.get())
    }

    /** The first-frame hook keeps app updates independent of a still-unread account inventory. */
    @Test
    fun periodicWorkInitializationWaitsForAnAuthoritativeBackupInventory() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        val application = context.applicationContext as WhiteNoiseApplication
        val dispatcher = StandardTestDispatcher()
        val scope = TestScope(dispatcher)

        application.ensurePeriodicWorkScheduled(scope)
        scope.advanceUntilIdle()

        val workManager = WorkManager.getInstance(context)
        assertEquals(0, workManager.getWorkInfosForUniqueWork("history_backup").get().size)
        assertEquals(0, workManager.getWorkInfosForUniqueWork("disappearing_message_sweep").get().size)
        assertEquals(
            if (BuildConfig.SELF_UPDATE_ENABLED) 1 else 0,
            workManager.getWorkInfosForUniqueWork("darkmatter-zapstore-update-check").get().size,
        )
    }

    @Test
    fun coldNotificationActionEnqueueInitializesWorkManagerThroughApplicationProvider() =
        runTest {
            val application = ApplicationProvider.getApplicationContext<WhiteNoiseApplication>()
            val action =
                NotificationAction(
                    kind = NotificationActionKind.MARK_READ,
                    target =
                        NotificationTarget(
                            accountRef = "cold-account",
                            groupIdHex = "cold-group",
                            messageIdHex = "cold-message",
                            kind = NotificationTargetKind.MESSAGE,
                        ),
                    notificationTag = "cold-account|cold-group",
                    notificationId = 2324,
                )

            assertTrue(application is Configuration.Provider)
            assertTrue(NotificationMarkReadWorker.enqueue(application, action))

            val workManager = WorkManager.getInstance(application)
            assertEquals(
                1,
                workManager
                    .getWorkInfosForUniqueWork(NotificationMarkReadWorker.notificationMarkReadWorkName(action))
                    .get()
                    .size,
            )
        }

    private fun String.functionBody(name: String): String {
        val signatureStart = indexOf("fun $name(")
        require(signatureStart >= 0) { "Missing function $name" }
        val bodyStart = indexOf('{', signatureStart)
        require(bodyStart >= 0) { "Missing body for $name" }

        var depth = 0
        for (index in bodyStart until length) {
            when (this[index]) {
                '{' -> depth += 1
                '}' -> {
                    depth -= 1
                    if (depth == 0) return substring(bodyStart + 1, index)
                }
            }
        }
        error("Unbalanced body for $name")
    }
}
