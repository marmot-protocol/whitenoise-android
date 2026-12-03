package dev.ipf.whitenoise.android.ui.common

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.ipf.whitenoise.android.core.ClipboardPasteAffordance
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Composable
internal fun rememberClipboardCanOfferPaste(clipboardManager: android.content.ClipboardManager?): Boolean {
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var canOfferPaste by remember(clipboardManager) {
        mutableStateOf(clipboardManager.canOfferTextPaste())
    }

    DisposableEffect(clipboardManager) {
        if (clipboardManager == null) {
            onDispose { }
        } else {
            val refresh = { canOfferPaste = clipboardManager.canOfferTextPaste() }
            val listener =
                android.content.ClipboardManager.OnPrimaryClipChangedListener {
                    refresh()
                }
            clipboardManager.addPrimaryClipChangedListener(listener)
            refresh()
            onDispose { clipboardManager.removePrimaryClipChangedListener(listener) }
        }
    }
    // Background clipboard callbacks can be missed; query again once Android gives this window focus.
    LaunchedEffect(clipboardManager, windowFocused) {
        if (windowFocused) canOfferPaste = clipboardManager.canOfferTextPaste()
    }

    return canOfferPaste
}

private fun android.content.ClipboardManager?.canOfferTextPaste(): Boolean =
    this?.primaryClipDescription?.hasMimeType(ClipboardPasteAffordance.TEXT_MIME_TYPE_PATTERN) ?: false

internal fun ClipboardManager.primaryClipPlainText(context: Context): String? = primaryClip?.plainText(context)

internal fun ClipData.plainText(context: Context): String? =
    takeIf { it.itemCount > 0 }
        ?.getItemAt(0)
        ?.coerceToText(context)
        ?.toString()

/** Call only from an explicit Paste action; false requests the trusted system Paste fallback. */
internal fun android.content.ClipboardManager?.withPrimaryClipForPaste(onPaste: (ClipData) -> Unit): Boolean {
    val clip =
        try {
            this?.primaryClip
        } catch (_: SecurityException) {
            null
        } ?: return false
    // Readability, not validation success, decides whether another Paste action is necessary.
    onPaste(clip)
    return true
}

internal fun clearSensitiveClipboard(context: Context) {
    val clipboard = context.getSystemService(android.content.ClipboardManager::class.java) ?: return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        clipboard.clearPrimaryClip()
    } else {
        clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
    }
}

/** How long a copied secret may stay on the clipboard before the app removes it. */
internal const val SENSITIVE_CLIP_LIFETIME_MS = 60_000L

/** How long a copy control shows its Copied state before returning to Copy. */
internal const val COPIED_FEEDBACK_MILLIS = 2_000L

/** Unique WorkManager name of the one pending sensitive-clip clear. */
internal const val SENSITIVE_CLIP_CLEAR_WORK = "sensitive_clipboard_clear"

private const val COPIED_MAC_KEY = "copied_hmac_sha256"
private const val COPIED_SALT_KEY = "copied_hmac_salt"

/** Unsalted digest input from older releases; read only so their pending clears still finish. */
private const val LEGACY_COPIED_DIGEST_KEY = "copied_sha256"
private const val SENSITIVE_CLIP_SALT_BYTES = 32
private const val SENSITIVE_CLIP_MAC = "HmacSHA256"
private const val COPIED_CLIP_ID_KEY = "dev.ipf.whitenoise.android.sensitive_clip_id"

/** Keeps a new secret copy from landing between a deadline's clipboard check and its clear. */
private val sensitiveClipLock = Any()

/**
 * Copies a secret marked sensitive and removes it about [SENSITIVE_CLIP_LIFETIME_MS] later.
 *
 * WorkManager owns the deadline, so leaving the screen, a cached or killed process and a reboot do
 * not cancel it; Android may run it somewhat late. A later secret copy replaces the pending clear.
 * The work stores a random clip identifier and an HMAC-SHA256 of the text under a fresh random salt, so
 * WorkManager's database holds no reusable fingerprint of the secret. The identifier lets the worker reject
 * replacement clips from their description before accessing the text. A clipboard hidden by Android
 * is still cleared at the deadline.
 */
internal fun copySensitiveToClipboard(
    context: Context,
    label: String,
    text: String,
) {
    val appContext = context.applicationContext
    val clipboard = appContext.getSystemService(ClipboardManager::class.java) ?: return
    val clipId = UUID.randomUUID().toString()
    val clip = ClipData.newPlainText(label, text)
    clip.description.extras =
        PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            putString(COPIED_CLIP_ID_KEY, clipId)
        }
    val clear =
        OneTimeWorkRequestBuilder<SensitiveClipboardClearWorker>()
            .setInitialDelay(SENSITIVE_CLIP_LIFETIME_MS, TimeUnit.MILLISECONDS)
            .setInputData(sensitiveClipClearInput(text, clipId))
            .build()
    synchronized(sensitiveClipLock) {
        clipboard.setPrimaryClip(clip)
        val work = WorkManager.getInstance(appContext)
        work.enqueueUniqueWork(SENSITIVE_CLIP_CLEAR_WORK, ExistingWorkPolicy.REPLACE, clear)
    }
}

/** The pending clear's input: the clip identifier, a fresh random salt and the text's HMAC under that salt. */
internal fun sensitiveClipClearInput(
    text: String,
    clipId: String,
): Data {
    val salt = ByteArray(SENSITIVE_CLIP_SALT_BYTES).also(SecureRandom()::nextBytes)
    return workDataOf(
        COPIED_MAC_KEY to sensitiveClipMac(salt, text),
        COPIED_SALT_KEY to salt,
        COPIED_CLIP_ID_KEY to clipId,
    )
}

/** Removes a copied secret at its deadline; see [copySensitiveToClipboard]. */
class SensitiveClipboardClearWorker(
    context: Context,
    params: WorkerParameters,
) : Worker(context, params) {
    /** Evaluates clipboard ownership and clears the original or platform-hidden secret. */
    override fun doWork(): Result {
        val copied = copiedTextMatcher()
        // Without the digest the clip's owner is unknown; clearing is safer than leaving a secret behind.
        synchronized(sensitiveClipLock) {
            if (copied == null) {
                clearSensitiveClipboard(applicationContext)
            } else {
                clearSensitiveClipIfUnchanged(applicationContext, copied, inputData.getString(COPIED_CLIP_ID_KEY))
            }
        }
        return Result.success()
    }

    /**
     * Matches the copied text against this work's salted HMAC. Work an older release enqueued before an update
     * carries its unsalted SHA-256 instead, still compared so that secret is cleared; new work never stores one.
     */
    private fun copiedTextMatcher(): ((String) -> Boolean)? {
        val mac = inputData.getByteArray(COPIED_MAC_KEY)
        val salt = inputData.getByteArray(COPIED_SALT_KEY)
        if (mac != null && salt != null) return { text -> MessageDigest.isEqual(sensitiveClipMac(salt, text), mac) }
        val legacy = inputData.getByteArray(LEGACY_COPIED_DIGEST_KEY) ?: return null
        return { text -> MessageDigest.isEqual(legacySensitiveClipDigest(text), legacy) }
    }
}

/** Rules out replacement clips from their description before accessing text. */
private fun clearSensitiveClipIfUnchanged(
    context: Context,
    copied: (String) -> Boolean,
    clipId: String?,
) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    val description =
        try {
            clipboard.primaryClipDescription
        } catch (_: SecurityException) {
            null
        }
    if (description != null && !description.matchesSensitiveCopy(clipId)) return
    // Without focus Android may hide the clip; clearing then is safer than leaving a secret behind.
    val current =
        try {
            if (description == null) null else clipboard.primaryClip
        } catch (_: SecurityException) {
            null
        }
    val text =
        current
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.text
            ?.toString()
    val sameCopy =
        current?.description?.matchesSensitiveCopy(clipId) == true &&
            text != null &&
            copied(text)
    if (current == null || sameCopy) clearSensitiveClipboard(context)
}

/** Preserves pending clears from older installs for their unmarked sensitive clips. */
private fun ClipDescription.matchesSensitiveCopy(clipId: String?): Boolean {
    val metadata = extras
    return metadata?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true &&
        metadata.getString(COPIED_CLIP_ID_KEY) == clipId
}

/** Authenticates the exact copied characters under a per-copy random [salt], for comparison without the secret. */
private fun sensitiveClipMac(
    salt: ByteArray,
    text: String,
): ByteArray {
    val mac = Mac.getInstance(SENSITIVE_CLIP_MAC)
    mac.init(SecretKeySpec(salt, SENSITIVE_CLIP_MAC))
    return mac.doFinal(text.toByteArray(Charsets.UTF_8))
}

/** The unsalted digest older releases stored; see [SensitiveClipboardClearWorker]. */
private fun legacySensitiveClipDigest(text: String): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
