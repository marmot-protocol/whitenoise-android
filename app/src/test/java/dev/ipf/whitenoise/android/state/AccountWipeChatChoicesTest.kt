package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPattern
import dev.ipf.whitenoise.android.notifications.ConversationVibrationPreferences
import dev.ipf.whitenoise.android.notifications.NotificationAction
import dev.ipf.whitenoise.android.notifications.NotificationActionKind
import dev.ipf.whitenoise.android.notifications.NotificationActionWorkData
import dev.ipf.whitenoise.android.notifications.NotificationMarkReadWorker
import dev.ipf.whitenoise.android.notifications.NotificationTarget
import dev.ipf.whitenoise.android.notifications.NotificationTargetKind
import dev.ipf.whitenoise.android.translation.TranslationOverride
import dev.ipf.whitenoise.android.translation.TranslationPreferences
import dev.ipf.whitenoise.android.ui.common.useTestWorkManager
import dev.ipf.whitenoise.android.ui.conversation.waveHiDismissalKey
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

/** Sign Out & Wipe removes the wiped account's per-chat choices and unsent camera captures, keeping other accounts'. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccountWipeChatChoicesTest {
    private val context: Application = RuntimeEnvironment.getApplication()
    private var wiped = false

    private val marmot =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "signOutAndWipe" -> {
                    wiped = true
                    WipeOutcomeFfi(
                        groupsLeft = 0u,
                        groupLeaveFailures = emptyList(),
                        keyPackagesDeleted = 1u,
                        keyPackageFailures = emptyList(),
                        localCleanup = LocalCleanupReportFfi(completed = true, reason = null),
                        groupsLeftToSiblings = 0u,
                        siblingsNotReached = false,
                    )
                }
                "listAccounts" -> listOfNotNull(account(WIPED_ACCOUNT).takeUnless { wiped }, account(SURVIVING_ACCOUNT))
                "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                "accountUnreadSummary", "chatList" -> emptyList<Any>()
                "signInAccount" -> Unit
                "toString" -> "AccountWipeChatChoicesMarmotFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> throw UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
            }
        } as MarmotInterface

    @Test
    fun completedWipeClearsTheWipedAccountsChatChoicesAndCameraCaptures() =
        runBlocking {
            val vibration = ConversationVibrationPreferences(context)
            val translation = TranslationPreferences(context)
            val waves = context.getSharedPreferences("whitenoise.wave_dismissals", Context.MODE_PRIVATE)
            listOf(WIPED_ACCOUNT, SURVIVING_ACCOUNT).forEach { account ->
                vibration.setPattern(account, GROUP, ConversationVibrationPattern.LONG)
                translation.setOverride(account, GROUP, TranslationOverride.ON)
                translation.setOutgoingTarget(account, GROUP, "de")
                waves.edit().putBoolean(waveHiDismissalKey(account, GROUP, MEMBER), true).commit()
            }
            val capture = File(File(context.cacheDir, MediaCacheDirs.CAMERA).apply { mkdirs() }, "capture_1.jpg")
            capture.writeText("test")
            useTestWorkManager(context)
            val work = WorkManager.getInstance(context)
            val queued =
                listOf(WIPED_ACCOUNT, SURVIVING_ACCOUNT).associateWith { account ->
                    OneTimeWorkRequestBuilder<NotificationMarkReadWorker>()
                        .setInitialDelay(1, TimeUnit.HOURS)
                        .addTag(NotificationActionWorkData.accountTag(account))
                        .build()
                        .also { work.enqueue(it).result.get() }
                }

            val result = checkNotNull(appState().signOutAndWipeActiveAccount())
            shadowOf(Looper.getMainLooper()).idle()
            translation.close()

            assertTrue(result.native.localCleanup.completed)
            assertEquals(ConversationVibrationPattern.SYSTEM_DEFAULT, vibration.pattern(WIPED_ACCOUNT, GROUP))
            assertEquals(ConversationVibrationPattern.LONG, vibration.pattern(SURVIVING_ACCOUNT, GROUP))
            assertEquals(TranslationOverride.INHERIT, translation.override(WIPED_ACCOUNT, GROUP))
            assertEquals(null, translation.outgoingTarget(WIPED_ACCOUNT, GROUP))
            assertEquals(TranslationOverride.ON, translation.override(SURVIVING_ACCOUNT, GROUP))
            assertEquals("de", translation.outgoingTarget(SURVIVING_ACCOUNT, GROUP))
            assertFalse(waves.contains(waveHiDismissalKey(WIPED_ACCOUNT, GROUP, MEMBER)))
            assertTrue(waves.contains(waveHiDismissalKey(SURVIVING_ACCOUNT, GROUP, MEMBER)))
            assertFalse(capture.exists())
            assertEquals(null, work.getWorkInfoById(queued.getValue(WIPED_ACCOUNT).id).get())
            val survivingWork = work.getWorkInfoById(queued.getValue(SURVIVING_ACCOUNT).id).get()
            assertEquals(WorkInfo.State.ENQUEUED, survivingWork?.state)
        }

    @Test
    fun notificationActionWorkIsTaggedWithTheHashedAccount() {
        val target = NotificationTarget(WIPED_ACCOUNT, GROUP, MEMBER, NotificationTargetKind.MESSAGE)
        val action = NotificationAction(NotificationActionKind.MARK_READ, target, "tag", 1)

        val tags = NotificationMarkReadWorker.notificationMarkReadRequest(action).tags

        assertTrue(NotificationActionWorkData.accountTag(WIPED_ACCOUNT) in tags)
        assertFalse(tags.any { WIPED_ACCOUNT in it })
        }

    private fun appState(): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore.forContext(context),
            accountIdHexResolver = { null },
            accounts = listOf(account(WIPED_ACCOUNT), account(SURVIVING_ACCOUNT)),
            activeAccountRef = WIPED_ACCOUNT,
        ).also { state ->
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime(rootPath = "test", marmot = marmot))
        }

    private fun account(label: String) =
        AccountSummaryFfi(
            label = label,
            accountIdHex =
                label
                    .hashCode()
                    .toUInt()
                    .toString(16)
                    .padStart(8, '0'),
            localSigning = true,
            externalSigning = false,
            signedOut = false,
            running = true,
            unlinked = false,
        )

    private companion object {
        const val WIPED_ACCOUNT = "wiped-account"
        const val SURVIVING_ACCOUNT = "surviving-account"
        const val GROUP = "aa11bb22"
        const val MEMBER = "11aa22bb"
    }
}
