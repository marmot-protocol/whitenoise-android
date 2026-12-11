package dev.ipf.whitenoise.android.updates

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import dev.ipf.whitenoise.android.core.nostr.toHex
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

object AppSelfUpdateInstaller {
    private const val INVALID_SESSION_ID = -1
    private const val SESSION_ENTRY_NAME = "self_update.apk"
    private val activeSessionId = AtomicInteger(INVALID_SESSION_ID)

    /** Returns whether Android currently allows this app to request package installation. */
    fun canRequestPackageInstalls(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return context.packageManager.canRequestPackageInstalls()
    }

    fun installPermissionSettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        ).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    /**
     * Parses the installed app and downloaded APK before installation, independently of the
     * publisher-provided download hash.
     */
    fun isTrustedUpdatePackage(
        context: Context,
        apkFile: File,
        expectedVersion: String,
    ): Boolean =
        runCatching {
            val packageManager = context.packageManager
            val installed =
                packageManager
                    .getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                    .toAppPackageIdentity()
            val candidate =
                packageManager
                    .getPackageArchiveInfo(apkFile.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
                    ?.toAppPackageIdentity()
            installed != null &&
                candidate != null &&
                isTrustedSelfUpdatePackage(installed, candidate, expectedVersion)
        }.getOrDefault(false)

    /** Hooks for cancellation arbitration and testing around [launchInstall] staging and callback setup. */
    internal data class InstallSessionHooks(
        val shouldCommit: () -> Boolean = { true },
        val claimCommit: () -> Boolean = shouldCommit,
        val writeApkToSession: (PackageInstaller.Session, File, Long, () -> Boolean) -> Boolean =
            ::streamApkIntoSession,
        val createStatusSender: (Context, Int) -> IntentSender = { ctx, id ->
            installStatusPendingIntent(ctx, id).intentSender
        },
    )

    /**
     * Streams a verified APK into an Android [PackageInstaller] session, prepares the explicit
     * status callback before claiming submission, commits the session, and deletes the cached APK.
     */
    fun launchInstall(
        context: Context,
        apkFile: File,
        hooks: InstallSessionHooks = InstallSessionHooks(),
    ): Boolean {
        val apkLength = apkFile.length()
        if (!apkFile.isFile || apkLength <= 0L || !hooks.shouldCommit()) {
            AppSelfUpdateStorage.deleteFile(apkFile)
            return false
        }
        val packageInstaller = context.packageManager.packageInstaller
        var sessionId = INVALID_SESSION_ID
        var committed = false
        try {
            val params = buildSessionParams(context, apkLength)
            sessionId = packageInstaller.createSession(params)
            activeSessionId.set(sessionId)
            packageInstaller.openSession(sessionId).use { session ->
                val written = hooks.writeApkToSession(session, apkFile, apkLength, hooks.shouldCommit)
                val statusSender =
                    if (written && hooks.shouldCommit()) {
                        hooks.createStatusSender(context, sessionId)
                    } else {
                        null
                    }
                if (statusSender != null && hooks.claimCommit()) {
                    session.commit(statusSender)
                    committed = true
                }
            }
        } catch (_: Exception) {
            committed = false
        } finally {
            activeSessionId.compareAndSet(sessionId, INVALID_SESSION_ID)
            if (!committed && sessionId != INVALID_SESSION_ID) {
                runCatching { packageInstaller.abandonSession(sessionId) }
            }
            AppSelfUpdateStorage.deleteFile(apkFile)
        }
        return committed
    }

    /** Abandons uncommitted sessions owned by this app that are neither actively staging nor pending confirmation. */
    fun abandonStaleSessions(context: Context) {
        val activeId = activeSessionId.get()
        val pendingId = AppSelfUpdateInstallCallbacks.pendingSessionId()
        runCatching {
            val packageInstaller = context.packageManager.packageInstaller
            for (session in packageInstaller.mySessions) {
                val isCommittedOrSealed = session.isCommitted || session.isSealed
                val isInFlight = session.sessionId == activeId || session.sessionId == pendingId
                if (!isCommittedOrSealed && !isInFlight) {
                    runCatching { packageInstaller.abandonSession(session.sessionId) }
                }
            }
        }
    }

    /** Builds full-install [PackageInstaller.SessionParams] pinned to this app and user confirmation. */
    internal fun buildSessionParams(
        context: Context,
        apkLength: Long,
    ): PackageInstaller.SessionParams =
        PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(apkLength)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            }
        }

    /** Copies verified APK bytes into [session], stopping early when [shouldCommit] becomes false. */
    private fun streamApkIntoSession(
        session: PackageInstaller.Session,
        apkFile: File,
        apkLength: Long,
        shouldCommit: () -> Boolean,
    ): Boolean {
        var copied = 0L
        var completed = false
        apkFile.inputStream().use { input ->
            session.openWrite(SESSION_ENTRY_NAME, 0L, apkLength).use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var read = 0
                while (shouldCommit() && input.read(buffer).also { read = it } != -1) {
                    output.write(buffer, 0, read)
                    copied += read
                }
                completed = shouldCommit()
                if (completed && copied != apkLength) {
                    throw IOException("APK size changed while streaming into install session")
                }
                if (completed) {
                    session.fsync(output)
                }
            }
        }
        return completed
    }

    /** Creates an explicit, mutable broadcast PendingIntent addressed to [AppSelfUpdateInstallReceiver]. */
    internal fun installStatusPendingIntent(
        context: Context,
        sessionId: Int,
    ): PendingIntent {
        val callbackIntent =
            Intent(context, AppSelfUpdateInstallReceiver::class.java).apply {
                action = AppSelfUpdateInstallReceiver.ACTION_INSTALL_STATUS
            }
        val flags =
            PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(context, sessionId, callbackIntent, flags)
    }

    private fun PackageInfo.toAppPackageIdentity(): AppPackageIdentity? {
        val signing = signingInfo ?: return null
        val currentSigners = signing.apkContentsSigners?.mapTo(mutableSetOf(), ::sha256Hex).orEmpty()
        val signerHistory =
            if (signing.hasMultipleSigners()) {
                currentSigners
            } else {
                signing.signingCertificateHistory?.mapTo(mutableSetOf(), ::sha256Hex).orEmpty()
            }
        return AppPackageIdentity(
            packageName = packageName,
            versionName = versionName.orEmpty(),
            versionCode = longVersionCode,
            currentSignerSha256 = currentSigners,
            signerHistorySha256 = signerHistory,
            hasMultipleSigners = signing.hasMultipleSigners(),
        )
    }

    private fun sha256Hex(signature: android.content.pm.Signature): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(signature.toByteArray())
            .toHex()
}
