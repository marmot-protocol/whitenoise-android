@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.updates

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.ResolveInfo
import android.os.BadParcelableException
import android.os.Parcel
import android.os.Parcelable
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppSelfUpdateInstallReceiverTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        AppSelfUpdateInstallCallbacks.clear()
        AppUpdateForegroundState.isForeground = true
    }

    @After
    fun tearDown() {
        AppSelfUpdateInstallCallbacks.clear()
        AppUpdateForegroundState.isForeground = false
    }

    @Test
    fun installReceiverIsRegisteredAsNonExported() {
        val receiverInfo =
            context.packageManager.getReceiverInfo(
                ComponentName(context, AppSelfUpdateInstallReceiver::class.java),
                0,
            )
        assertFalse("AppSelfUpdateInstallReceiver must not be exported", receiverInfo.exported)
    }

    @Test
    fun installReceiverLaunchesSystemConfirmationDialogWithNewTaskFlag() {
        val confirmAction = "android.content.pm.action.CONFIRM_INSTALL"
        val systemPackage = "com.android.packageinstaller"
        val systemActivity = "com.android.packageinstaller.InstallStaging"
        val confirmIntent =
            Intent(confirmAction).apply {
                setClassName(systemPackage, systemActivity)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        registerResolvedActivity(
            intent = confirmIntent,
            packageName = systemPackage,
            activityName = systemActivity,
            appFlags = ApplicationInfo.FLAG_SYSTEM,
        )

        val capturingContext = CapturingContext(context)
        val statusIntent =
            Intent(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, PENDING_SESSION_ID)
                putExtra(Intent.EXTRA_INTENT, confirmIntent)
            }

        AppSelfUpdateInstallReceiver().onReceive(capturingContext, statusIntent)

        val launched = requireNotNull(capturingContext.startedIntent)
        assertEquals(confirmAction, launched.action)
        assertEquals(ComponentName(systemPackage, systemActivity), launched.component)
        assertTrue(launched.hasFlag(Intent.FLAG_ACTIVITY_NEW_TASK))
        assertFalse(launched.hasFlag(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    @Test
    fun installReceiverRetainsConfirmationWhileBackgroundedAndResumesInForeground() {
        grantNotificationPermission()
        AppUpdateForegroundState.isForeground = false
        val packageInstaller = context.packageManager.packageInstaller
        val sessionId =
            packageInstaller.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL),
            )
        val confirmAction = "android.content.pm.action.CONFIRM_INSTALL"
        val systemPackage = "com.android.packageinstaller"
        val systemActivity = "com.android.packageinstaller.InstallStaging"
        val confirmIntent = Intent(confirmAction).setClassName(systemPackage, systemActivity)
        registerResolvedActivity(
            intent = confirmIntent,
            packageName = systemPackage,
            activityName = systemActivity,
            appFlags = ApplicationInfo.FLAG_SYSTEM,
        )

        val capturingContext = CapturingContext(context)
        val statusIntent =
            Intent(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                putExtra(Intent.EXTRA_INTENT, confirmIntent)
            }

        AppSelfUpdateInstallReceiver().onReceive(capturingContext, statusIntent)

        assertNull("Background callback must retain confirmation instead of launching", capturingContext.startedIntent)
        assertTrue(AppSelfUpdateInstallCallbacks.hasPendingConfirmation())
        assertEquals(sessionId, AppSelfUpdateInstallCallbacks.pendingSessionId())
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val posted = shadowOf(notificationManager).allNotifications
        assertTrue(posted.any { it.channelId == NotificationChannelSpec.APP_UPDATES.id })

        assertTrue(AppSelfUpdateInstallCallbacks.resumePendingConfirmation(capturingContext))
        val resumed = requireNotNull(capturingContext.startedIntent)
        assertEquals(confirmAction, resumed.action)
        assertEquals(ComponentName(systemPackage, systemActivity), resumed.component)
        assertTrue(resumed.hasFlag(Intent.FLAG_ACTIVITY_NEW_TASK))
        assertFalse(AppSelfUpdateInstallCallbacks.hasPendingConfirmation())
        assertTrue(shadowOf(notificationManager).allNotifications.isEmpty())
    }

    @Test
    fun installReceiverSurfacesPostConfirmationFailureViaCallbackAndNotification() {
        grantNotificationPermission()
        val packageInstaller = context.packageManager.packageInstaller
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val receiver = AppSelfUpdateInstallReceiver()
        var failureCallbacks = 0
        AppSelfUpdateInstallCallbacks.setFailureListener { failureCallbacks += 1 }

        val abortedSessionId =
            packageInstaller.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL),
            )
        receiver.onReceive(
            context,
            Intent(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, abortedSessionId)
            },
        )
        assertEquals(0, failureCallbacks)
        assertTrue(shadowOf(notificationManager).allNotifications.isEmpty())

        val failedSessionId =
            packageInstaller.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL),
            )
        receiver.onReceive(
            context,
            Intent(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_STORAGE)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, failedSessionId)
            },
        )
        assertEquals(1, failureCallbacks)
        assertTrue(packageInstaller.allSessions.isEmpty())
        val notifications = shadowOf(notificationManager).allNotifications
        assertEquals(1, notifications.size)
        val notification = notifications.single()
        assertEquals(NotificationChannelSpec.APP_UPDATES.id, notification.channelId)
        assertEquals(
            context.getString(R.string.app_self_update_install_failed),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )
    }

    @Test
    fun installReceiverRejectsNonSystemConfirmationTargetAndAbandonsSession() {
        val packageInstaller = context.packageManager.packageInstaller
        val sessionId =
            packageInstaller.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL),
            )
        val evilIntent =
            Intent("android.content.pm.action.CONFIRM_INSTALL").apply {
                setClassName("com.evil.hijacker", "com.evil.hijacker.FakeInstaller")
            }
        registerResolvedActivity(
            intent = evilIntent,
            packageName = "com.evil.hijacker",
            activityName = "com.evil.hijacker.FakeInstaller",
            appFlags = 0,
        )
        val capturingContext = CapturingContext(context)
        val statusIntent =
            Intent(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                putExtra(Intent.EXTRA_INTENT, evilIntent)
            }

        AppSelfUpdateInstallReceiver().onReceive(capturingContext, statusIntent)

        assertNull(capturingContext.startedIntent)
        assertTrue(packageInstaller.allSessions.isEmpty())
    }

    @Test
    fun installReceiverRejectsUnresolvedConfirmationTargetsInForegroundAndBackground() {
        grantNotificationPermission()
        val packageInstaller = context.packageManager.packageInstaller
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        for (foreground in listOf(true, false)) {
            AppSelfUpdateInstallCallbacks.clear()
            shadowOf(notificationManager).cancelAll()
            AppUpdateForegroundState.isForeground = foreground
            var failureCallbacks = 0
            AppSelfUpdateInstallCallbacks.setFailureListener { failureCallbacks += 1 }
            val sessionId =
                packageInstaller.createSession(
                    PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL),
                )
            val unresolvedIntent =
                Intent("android.content.pm.action.CONFIRM_INSTALL").apply {
                    setClassName("com.unknown.installer", "com.unknown.installer.ConfirmActivity")
                }
            val capturingContext = CapturingContext(context)
            val statusIntent =
                Intent(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                    putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                    putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                    putExtra(Intent.EXTRA_INTENT, unresolvedIntent)
                }

            AppSelfUpdateInstallReceiver().onReceive(capturingContext, statusIntent)

            assertNull("Unresolved target must never launch (foreground=$foreground)", capturingContext.startedIntent)
            assertFalse(
                "Unresolved target must never be retained (foreground=$foreground)",
                AppSelfUpdateInstallCallbacks.hasPendingConfirmation(),
            )
            assertTrue(packageInstaller.allSessions.isEmpty())
            assertEquals(1, failureCallbacks)
            val notifications = shadowOf(notificationManager).allNotifications
            assertEquals(1, notifications.size)
            val notification = notifications.single()
            assertNull("Unresolved target must not offer a confirmation PendingIntent", notification.contentIntent)
            assertEquals(
                context.getString(R.string.app_self_update_install_failed),
                notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            )
        }
    }

    @Test
    fun installReceiverBindsImplicitSystemConfirmationToVerifiedComponent() {
        val confirmAction = "android.content.pm.action.CONFIRM_INSTALL"
        val systemPackage = "com.android.packageinstaller"
        val systemActivity = "com.android.packageinstaller.InstallStaging"
        val implicitConfirmIntent = Intent(confirmAction)
        registerResolvedActivity(
            intent = implicitConfirmIntent,
            packageName = systemPackage,
            activityName = systemActivity,
            appFlags = ApplicationInfo.FLAG_SYSTEM,
        )
        val capturingContext = CapturingContext(context)
        val statusIntent =
            Intent(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, PENDING_SESSION_ID)
                putExtra(Intent.EXTRA_INTENT, implicitConfirmIntent)
            }

        AppSelfUpdateInstallReceiver().onReceive(capturingContext, statusIntent)

        val launched = requireNotNull(capturingContext.startedIntent)
        assertEquals(ComponentName(systemPackage, systemActivity), launched.component)
    }

    @Test
    fun installReceiverGuardsAgainstSelfTargetWrongActionAndUnreadableExtras() {
        val capturingContext = CapturingContext(context)
        val receiver = AppSelfUpdateInstallReceiver()

        receiver.onReceive(
            capturingContext,
            Intent("com.example.WRONG_ACTION").apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                putExtra(Intent.EXTRA_INTENT, Intent("android.content.pm.action.CONFIRM_INSTALL"))
            },
        )
        assertNull(capturingContext.startedIntent)

        receiver.onReceive(
            capturingContext,
            Intent(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                putExtra(Intent.EXTRA_INTENT, Intent().setPackage(context.packageName))
            },
        )
        assertNull(capturingContext.startedIntent)

        val unreadable =
            Intent(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra("poison", ThrowingParcelable)
            }
        val parcel = Parcel.obtain()
        try {
            unreadable.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            val roundTripped = Intent.CREATOR.createFromParcel(parcel)
            receiver.onReceive(capturingContext, roundTripped)
        } finally {
            parcel.recycle()
        }
        assertNull(capturingContext.startedIntent)

        val packageInstaller = context.packageManager.packageInstaller
        val sessionId =
            packageInstaller.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL),
            )
        val unavailableConfirmIntent = Intent("android.content.pm.action.UNHANDLED_CONFIRM")
        registerResolvedActivity(
            intent = unavailableConfirmIntent,
            packageName = "com.android.packageinstaller",
            activityName = "com.android.packageinstaller.InstallStaging",
            appFlags = ApplicationInfo.FLAG_SYSTEM,
        )
        receiver.onReceive(
            UnavailableActivityContext(context),
            Intent(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_PENDING_USER_ACTION)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, sessionId)
                putExtra(Intent.EXTRA_INTENT, unavailableConfirmIntent)
            },
        )
        assertTrue(packageInstaller.allSessions.isEmpty())
    }

    @Test
    fun installReceiverHandlesSuccessAndFailureStatusesAndAbandonsFailedSession() {
        val packageInstaller = context.packageManager.packageInstaller
        val receiver = AppSelfUpdateInstallReceiver()

        receiver.onReceive(
            context,
            Intent(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_SUCCESS)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, SUCCESS_SESSION_ID)
            },
        )

        val failedSessionId =
            packageInstaller.createSession(
                PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL),
            )
        receiver.onReceive(
            context,
            Intent(AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS).apply {
                putExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE_ABORTED)
                putExtra(PackageInstaller.EXTRA_SESSION_ID, failedSessionId)
            },
        )
        assertTrue(packageInstaller.allSessions.isEmpty())
    }

    private fun grantNotificationPermission() {
        shadowOf(context as Application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun registerResolvedActivity(
        intent: Intent,
        packageName: String,
        activityName: String,
        appFlags: Int,
    ) {
        val resolveInfo =
            ResolveInfo().apply {
                activityInfo =
                    ActivityInfo().apply {
                        this.packageName = packageName
                        this.name = activityName
                        applicationInfo =
                            ApplicationInfo().apply {
                                this.packageName = packageName
                                this.flags = appFlags
                            }
                    }
            }
        shadowOf(context.packageManager).addResolveInfoForIntent(intent, resolveInfo)
    }

    private fun Intent.hasFlag(flag: Int): Boolean = flags and flag == flag

    private class CapturingContext(
        base: Context,
    ) : ContextWrapper(base) {
        var startedIntent: Intent? = null
            private set

        override fun startActivity(intent: Intent) {
            startedIntent = intent
        }
    }

    private class UnavailableActivityContext(
        base: Context,
    ) : ContextWrapper(base) {
        override fun startActivity(intent: Intent) = throw ActivityNotFoundException("No package installer")
    }

    private object ThrowingParcelable : Parcelable {
        override fun describeContents(): Int = 0

        override fun writeToParcel(
            dest: Parcel,
            flags: Int,
        ) = Unit

        @JvmField
        val CREATOR: Parcelable.Creator<ThrowingParcelable> =
            object : Parcelable.Creator<ThrowingParcelable> {
                override fun createFromParcel(source: Parcel): ThrowingParcelable = throw BadParcelableException("bad")

                override fun newArray(size: Int): Array<ThrowingParcelable?> = arrayOfNulls(size)
            }
    }

    private companion object {
        private const val PENDING_SESSION_ID = 42
        private const val SUCCESS_SESSION_ID = 7
    }
}
