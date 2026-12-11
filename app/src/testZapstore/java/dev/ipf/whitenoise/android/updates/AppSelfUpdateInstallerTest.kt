@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.updates

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.appModuleFile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.xml.parsers.DocumentBuilderFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppSelfUpdateInstallerTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun packageInstallsAreAllowedBeforeAndroidO() {
        // The minSdk 30 manifest cannot load in an API 25 Robolectric sandbox, so override only this branch input.
        val originalSdk = Build.VERSION.SDK_INT
        shadowOf(context.packageManager).setCanRequestPackageInstalls(false)
        ReflectionHelpers.setStaticField(
            Build.VERSION::class.java,
            "SDK_INT",
            Build.VERSION_CODES.N_MR1,
        )

        try {
            assertTrue(AppSelfUpdateInstaller.canRequestPackageInstalls(context))
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", originalSdk)
        }
    }

    @Test
    fun packageInstallPermissionIsReadOnAndroidOAndLater() {
        val packageManager = shadowOf(context.packageManager)
        packageManager.setCanRequestPackageInstalls(false)
        assertFalse(AppSelfUpdateInstaller.canRequestPackageInstalls(context))

        packageManager.setCanRequestPackageInstalls(true)
        assertTrue(AppSelfUpdateInstaller.canRequestPackageInstalls(context))
    }

    @Test
    fun installPermissionSettingsTargetThisApplication() {
        val intent = AppSelfUpdateInstaller.installPermissionSettingsIntent(context)

        assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, intent.action)
        assertEquals(Uri.parse("package:${context.packageName}"), intent.data)
        assertTrue(intent.hasFlag(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    @Test
    fun sessionParamsAndPendingIntentEnforceExplicitUserConfirmedInstallContract() {
        val apkSize = TEST_APK_SIZE_BYTES
        val params = AppSelfUpdateInstaller.buildSessionParams(context, apkSize)
        assertEquals(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL,
            ReflectionHelpers.getField<Int>(params, "mode"),
        )
        assertEquals(context.packageName, ReflectionHelpers.getField<String>(params, "appPackageName"))
        assertEquals(apkSize, ReflectionHelpers.getField<Long>(params, "sizeBytes"))
        assertEquals(
            PackageInstaller.SessionParams.USER_ACTION_REQUIRED,
            ReflectionHelpers.getField<Int>(params, "requireUserAction"),
        )

        val pendingIntent = AppSelfUpdateInstaller.installStatusPendingIntent(context, sessionId = TEST_SESSION_ID)
        val shadowPending = shadowOf(pendingIntent)
        assertTrue(shadowPending.isBroadcastIntent)
        assertEquals(
            ComponentName(context, AppSelfUpdateInstallReceiver::class.java),
            shadowPending.savedIntent.component,
        )
        assertEquals(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS, shadowPending.savedIntent.action)
        assertTrue(shadowPending.flags and PendingIntent.FLAG_MUTABLE != 0)
        assertTrue(shadowPending.flags and PendingIntent.FLAG_UPDATE_CURRENT != 0)
    }

    @Test
    fun launchInstallCommitsPackageInstallerSessionAndDeletesCachedApkImmediately() {
        val payload = "verified-apk-bytes".toByteArray()
        val apk = verifiedApkFile(payload)
        val packageInstaller = context.packageManager.packageInstaller
        val finishedSessions = mutableListOf<Pair<Int, Boolean>>()
        val callback =
            object : PackageInstaller.SessionCallback() {
                override fun onCreated(sessionId: Int) = Unit

                override fun onBadgingChanged(sessionId: Int) = Unit

                override fun onActiveChanged(
                    sessionId: Int,
                    active: Boolean,
                ) = Unit

                override fun onProgressChanged(
                    sessionId: Int,
                    progress: Float,
                ) = Unit

                override fun onFinished(
                    sessionId: Int,
                    success: Boolean,
                ) {
                    finishedSessions += sessionId to success
                }
            }
        packageInstaller.registerSessionCallback(callback, Handler(Looper.getMainLooper()))

        try {
            assertTrue(AppSelfUpdateInstaller.launchInstall(context, apk))
            assertFalse("Cached APK must be deleted immediately after session commit", apk.exists())

            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, finishedSessions.size)
            assertTrue(finishedSessions.single().second)
            val sessionInfo = packageInstaller.getSessionInfo(finishedSessions.single().first)
            assertNotNull(sessionInfo)
            assertEquals(context.packageName, sessionInfo?.appPackageName)
        } finally {
            packageInstaller.unregisterSessionCallback(callback)
        }
    }

    @Test
    fun launchInstallRejectsMissingOrEmptyApkAndCreatesNoSession() {
        val packageInstaller = context.packageManager.packageInstaller
        val missing = File(AppSelfUpdateStorage.updatesDirectory(context), "missing.apk")
        assertFalse(AppSelfUpdateInstaller.launchInstall(context, missing))
        assertTrue(packageInstaller.allSessions.isEmpty())

        val empty = verifiedApkFile(ByteArray(0))
        assertTrue(empty.exists())
        assertFalse(AppSelfUpdateInstaller.launchInstall(context, empty))
        assertFalse(empty.exists())
        assertTrue(packageInstaller.allSessions.isEmpty())
    }

    @Test
    fun launchInstallAbandonsSessionAndDeletesApkWhenSessionWriteFails() {
        val apk = verifiedApkFile("apk-bytes".toByteArray())
        val packageInstaller = context.packageManager.packageInstaller

        val launched =
            AppSelfUpdateInstaller.launchInstall(
                context = context,
                apkFile = apk,
                hooks =
                    AppSelfUpdateInstaller.InstallSessionHooks(
                        writeApkToSession = { _, _, _, _ -> throw IOException("simulated write failure") },
                    ),
            )

        assertFalse(launched)
        assertFalse("Cached APK must be deleted on session error", apk.exists())
        assertTrue("Failed session must be abandoned", packageInstaller.allSessions.isEmpty())
    }

    @Test
    fun launchInstallSkipsCommitAndAbandonsSessionWhenCancelledDuringStaging() {
        val apk = verifiedApkFile("verified-apk-bytes".toByteArray())
        val packageInstaller = context.packageManager.packageInstaller
        val shouldCommit = AtomicBoolean(true)
        val finishedSessions = mutableListOf<Pair<Int, Boolean>>()
        val callback =
            object : PackageInstaller.SessionCallback() {
                override fun onCreated(sessionId: Int) = Unit

                override fun onBadgingChanged(sessionId: Int) = Unit

                override fun onActiveChanged(
                    sessionId: Int,
                    active: Boolean,
                ) = Unit

                override fun onProgressChanged(
                    sessionId: Int,
                    progress: Float,
                ) = Unit

                override fun onFinished(
                    sessionId: Int,
                    success: Boolean,
                ) {
                    finishedSessions += sessionId to success
                }
            }
        packageInstaller.registerSessionCallback(callback, Handler(Looper.getMainLooper()))

        try {
            val launched =
                AppSelfUpdateInstaller.launchInstall(
                    context = context,
                    apkFile = apk,
                    hooks =
                        AppSelfUpdateInstaller.InstallSessionHooks(
                            shouldCommit = shouldCommit::get,
                            writeApkToSession = { session, _, length, canCommit ->
                                assertTrue(canCommit())
                                session.openWrite("self_update.apk", 0L, length).use { output ->
                                    output.write(byteArrayOf(1, 2))
                                }
                                shouldCommit.set(false)
                                true
                            },
                        ),
                )

            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("Cancelled staging must not commit", launched)
            assertFalse("Cached APK must be deleted on cancel", apk.exists())
            assertTrue("Cancelled session must be abandoned", packageInstaller.allSessions.isEmpty())
            assertTrue("session.commit must not succeed after cancel", finishedSessions.none { it.second })
        } finally {
            packageInstaller.unregisterSessionCallback(callback)
        }
    }

    @Test
    fun launchInstallPreparesStatusCallbackBeforeClaimingCommit() {
        val apk = verifiedApkFile("verified-apk-bytes".toByteArray())
        val packageInstaller = context.packageManager.packageInstaller
        val events = mutableListOf<String>()

        val launched =
            AppSelfUpdateInstaller.launchInstall(
                context = context,
                apkFile = apk,
                hooks =
                    AppSelfUpdateInstaller.InstallSessionHooks(
                        shouldCommit = { true },
                        claimCommit = {
                            events += "claim"
                            false
                        },
                        createStatusSender = { ctx, id ->
                            events += "callback"
                            AppSelfUpdateInstaller.installStatusPendingIntent(ctx, id).intentSender
                        },
                    ),
            )

        assertFalse(launched)
        assertEquals(listOf("callback", "claim"), events)
        assertFalse(apk.exists())
        assertTrue(packageInstaller.allSessions.isEmpty())
    }

    @After
    fun tearDown() {
        AppSelfUpdateInstallCallbacks.clear()
    }

    @Test
    fun sweepStaleApksAbandonsUncommittedSessionsAndKeepsCommittedOrPendingSessions() {
        val packageInstaller = context.packageManager.packageInstaller
        val staleSessionId =
            packageInstaller.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL),
            )
        val committedSessionId =
            packageInstaller.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL),
            )
        val committedInfo = requireNotNull(packageInstaller.getSessionInfo(committedSessionId))
        ReflectionHelpers.setField(committedInfo, "isCommitted", true)

        val pendingSessionId =
            packageInstaller.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL),
            )
        AppSelfUpdateInstallCallbacks.retainPendingConfirmation(
            context,
            pendingSessionId,
            Intent("android.content.pm.action.CONFIRM_INSTALL"),
        )

        AppSelfUpdateStorage.sweepStaleApks(context)

        assertNull("Uncommitted stale session must be abandoned", packageInstaller.getSessionInfo(staleSessionId))
        assertNotNull("Committed session must be kept", packageInstaller.getSessionInfo(committedSessionId))
        assertNotNull("Pending confirmation session must be kept", packageInstaller.getSessionInfo(pendingSessionId))
    }

    @Test
    fun filePathsXmlNoLongerExposesAppUpdatesDirectory() {
        val doc =
            DocumentBuilderFactory
                .newInstance()
                .newDocumentBuilder()
                .parse(appModuleFile("src/main/res/xml/file_paths.xml"))
        val nodes = doc.documentElement.childNodes
        for (index in 0 until nodes.length) {
            val element = nodes.item(index) as? org.w3c.dom.Element ?: continue
            val name = element.getAttribute("name")
            val path = element.getAttribute("path")
            assertFalse("file_paths.xml must not expose app_updates name", name == AppSelfUpdateStorage.CACHE_DIR_NAME)
            assertFalse(
                "file_paths.xml must not expose app_updates path",
                path.contains(AppSelfUpdateStorage.CACHE_DIR_NAME),
            )
        }
    }

    private fun verifiedApkFile(bytes: ByteArray = "apk".toByteArray()): File =
        AppSelfUpdateStorage.apkFileForVersion(context, "2026.8.7").apply {
            writeBytes(bytes)
        }

    private fun Intent.hasFlag(flag: Int): Boolean = flags and flag == flag

    private companion object {
        private const val TEST_APK_SIZE_BYTES = 12_345L
        private const val TEST_SESSION_ID = 99
    }
}
