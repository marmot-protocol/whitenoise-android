@file:Suppress("TooManyFunctions")

package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.annotation.VisibleForTesting
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.media.exportFileName
import dev.ipf.whitenoise.android.media.exportMime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.coroutines.cancellation.CancellationException

private const val MAX_DOCUMENT_EXTENSION_LENGTH = 12
internal const val ANDROID_PACKAGE_MIME = "application/vnd.android.package-archive"
internal const val GENERIC_BINARY_MIME = "application/octet-stream"
internal const val ANDROID_PACKAGE_EXTENSION = "apk"
private const val INERT_BINARY_EXTENSION = "bin"
internal val ANDROID_PACKAGE_MIMES =
    setOf(
        ANDROID_PACKAGE_MIME,
        "application/x-apk",
        "application/apk",
        "application/vnd.android.package",
    )
internal val SPLIT_ANDROID_PACKAGE_EXTENSIONS =
    setOf(
        "apks",
        "xapk",
        "apkm",
    )

/**
 * Types a browser or viewer may render as live content. Opening one runs its scripts and fetches its remote
 * resources, which tells the sender when, and from which IP address, the attachment was opened. These open as
 * text; saving to Downloads keeps the original type for deliberate use.
 */
private val ACTIVE_CONTENT_MIMES =
    setOf(
        "text/html",
        "application/xhtml+xml",
        "image/svg+xml",
        "text/xml",
        "application/xml",
        "text/javascript",
        "application/javascript",
        "application/x-javascript",
        "application/ecmascript",
        "text/ecmascript",
        "message/rfc822",
        "multipart/related",
        "application/x-mimearchive",
    )
private val ACTIVE_CONTENT_EXTENSIONS =
    setOf(
        "htm",
        "html",
        "shtml",
        "xht",
        "xhtml",
        "svg",
        "svgz",
        "xml",
        "xsl",
        "xslt",
        "xsd",
        "rss",
        "atom",
        "eml",
        "js",
        "mjs",
        "mht",
        "mhtml",
        "hta",
    )
private const val INERT_TEXT_MIME = "text/plain"
private const val INERT_TEXT_EXTENSION = "txt"

/**
 * The sender chooses both the file name and the declared type. When they name two different known types, the cached
 * copy takes the declared type's extension, so FileProvider reports the same type the opening app is launched with.
 * A generic declared type keeps the name's extension. Package and active-content names keep their own stricter
 * handling in [inertDocumentExtension] and dispatch; any other name declared as a package takes `.apk`.
 */
@VisibleForTesting
internal fun documentHandoffExtension(
    fileName: String,
    mediaType: String,
    extensionForMime: (String) -> String? = {
        android.webkit.MimeTypeMap
            .getSingleton()
            .getExtensionFromMimeType(it)
    },
    mimeForExtension: (String) -> String? = ::platformMimeForExtension,
): String {
    val declaredMime = normalizeDocumentMime(mediaType)
    val fromName =
        safeDocumentDisplayName(fileName).substringAfterLast('.', "").lowercase().takeIf(::isDocumentExtension)
    // Dispatch launches any package type, including MIME aliases the platform map lacks, as an Android package.
    val fromType =
        if (isAndroidPackageMime(declaredMime)) {
            ANDROID_PACKAGE_EXTENSION
        } else {
            extensionForMime(declaredMime)?.lowercase()?.takeIf(::isDocumentExtension)
        }
    val nameMime = fromName?.let(mimeForExtension)?.let(::normalizeDocumentMime)
    val nameDisagrees =
        fromName != null &&
            fromType != null &&
            nameMime != null &&
            nameMime != declaredMime &&
            declaredMime != GENERIC_DOCUMENT_MIME &&
            fromName != ANDROID_PACKAGE_EXTENSION &&
            fromName !in SPLIT_ANDROID_PACKAGE_EXTENSIONS &&
            !isActiveContentExtension(fromName, mimeForExtension)
    return (if (nameDisagrees) fromType else fromName ?: fromType) ?: "bin"
}

private const val GENERIC_DOCUMENT_MIME = "application/octet-stream"

private fun isDocumentExtension(candidate: String): Boolean {
    val bounded = candidate.length in 1..MAX_DOCUMENT_EXTENSION_LENGTH
    return bounded && candidate.all(Char::isLetterOrDigit)
}

/**
 * FileProvider reports a cached document's type from its extension, so the cached copy must agree with the
 * inert open type: split-APK bundles (and blocked APKs when self-update is disabled) are cached as opaque
 * binary files, and an active extension or active sender type is cached as text.
 */
@VisibleForTesting
internal fun inertDocumentExtension(
    extension: String,
    mediaType: String,
    selfUpdateEnabled: Boolean = BuildConfig.SELF_UPDATE_ENABLED,
): String {
    val normalizedExtension = extension.lowercase(java.util.Locale.ROOT)
    val normalizedMime = normalizeDocumentMime(mediaType)
    val isAndroidPackage =
        normalizedExtension == ANDROID_PACKAGE_EXTENSION || isAndroidPackageMime(normalizedMime)
    val isBlockedPackage =
        normalizedExtension in SPLIT_ANDROID_PACKAGE_EXTENSIONS || (!selfUpdateEnabled && isAndroidPackage)
    return when {
        isBlockedPackage -> INERT_BINARY_EXTENSION
        isActiveContentExtension(normalizedExtension) || isActiveContentMime(normalizedMime) -> INERT_TEXT_EXTENSION
        else -> extension
    }
}

@VisibleForTesting
internal fun isActiveContentMime(mime: String): Boolean = mime in ACTIVE_CONTENT_MIMES || mime.endsWith("+xml")

/**
 * Whether opening apps see a file named with [extension] as active content: a listed extension, or one the
 * platform types as active, such as an XML dialect (`.xsd`, `.rss`) or a saved web archive. FileProvider reports
 * the platform type, so a short list alone misses those.
 */
@VisibleForTesting
internal fun isActiveContentExtension(
    extension: String,
    platformMime: (String) -> String? = ::platformMimeForExtension,
): Boolean {
    val normalized = extension.lowercase(java.util.Locale.ROOT)
    return normalized in ACTIVE_CONTENT_EXTENSIONS ||
        platformMime(normalized)?.let { isActiveContentMime(normalizeDocumentMime(it)) } == true
}

private fun platformMimeForExtension(extension: String): String? =
    runCatching {
        android.webkit.MimeTypeMap
            .getSingleton()
            .getMimeTypeFromExtension(extension)
    }.getOrNull()

/**
 * Dispatch an already materialized [source] via the app's FileProvider.
 * Verified APKs use the dedicated package-install action; general files keep
 * the platform view action. The stable source is reused by Save and later taps.
 *
 * Distinguishes "no app claims this MIME" ([OpenAttachmentResult.NoHandler])
 * from "we couldn't even try" ([OpenAttachmentResult.Error]) so the caller
 * can surface the right toast.
 *
 * `resolveActivity`/`queryIntentActivities` are intentionally NOT used to
 * pre-flight the launch: under Android 11+ package visibility they return
 * null for any handler whose package isn't declared in `<queries>`, even
 * when the activity exists and `startActivity` would launch it. Catching
 * `ActivityNotFoundException` from `startActivity` is the authoritative
 * "nothing handles this MIME" signal.
 *
 * Shared plaintext is trimmed oldest-first to a byte cap after every
 * publication and by the age-based startup janitor. It is not deleted on
 * screen exit because the external reader may still hold the FileProvider URI.
 */
@Suppress("LongParameterList") // Flavor, SDK, permission, and archive-validation hooks stay explicit for testing.
internal suspend fun openAttachmentExternally(
    context: android.content.Context,
    source: java.io.File,
    mediaType: String,
    fileName: String,
    selfUpdateEnabled: Boolean = BuildConfig.SELF_UPDATE_ENABLED,
    sdkInt: Int = Build.VERSION.SDK_INT,
    canRequestPackageInstalls: () -> Boolean = {
        runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)
    },
    dispatchGuard: AttachmentDispatchGuard? = null,
    isValidAndroidPackage: (java.io.File) -> Boolean = ::isValidAndroidPackageArchive,
): OpenAttachmentResult {
    val verification = source.documentVerification
    val packageCandidate = isAndroidPackageOpenCandidate(mediaType, fileName)
    val refusal =
        when {
            isSplitAndroidPackageFileName(fileName) || (!selfUpdateEnabled && packageCandidate) ->
                OpenAttachmentResult.InstallUnsupported
            verification?.canOpenDocument(packageCandidate) == false -> OpenAttachmentResult.SaveOnly
            else -> null
        }
    if (refusal != null) return refusal
    val attachmentMediaType = verification?.exportMime ?: mediaType
    val attachmentName = verification?.exportFileName ?: fileName
    return withContext(Dispatchers.IO) { validatedOpenAttachmentSource(source) }
        ?.let { completeSource ->
            val classification =
                withContext(Dispatchers.IO) {
                    classifyAttachmentOpen(
                        mediaType = attachmentMediaType,
                        fileName = attachmentName,
                        selfUpdateEnabled = selfUpdateEnabled,
                        isValidAndroidPackage = { isValidAndroidPackage(completeSource) },
                    )
                }
            when (classification) {
                is AttachmentOpenClassification.Ready ->
                    openReadyAttachment(
                        context = context,
                        source = completeSource,
                        mediaType = classification.mediaType,
                        contentUri = { openAttachmentContentUri(context, it, attachmentName, attachmentMediaType) },
                        selfUpdateEnabled = selfUpdateEnabled,
                        sdkInt = sdkInt,
                        canRequestPackageInstalls = canRequestPackageInstalls,
                        dispatchGuard = dispatchGuard,
                    )
                AttachmentOpenClassification.UnsupportedAndroidPackage -> OpenAttachmentResult.InstallUnsupported
                AttachmentOpenClassification.InvalidAndroidPackage -> OpenAttachmentResult.InvalidPackage
            }
        }
        ?: OpenAttachmentResult.MissingArtifact
}

/** Launches [source] as the inert [mediaType]; [contentUri] resolves the link the viewer gets. */
@Suppress("LongParameterList") // The launch type, link and permission hooks stay explicit for testing.
private suspend fun openReadyAttachment(
    context: Context,
    source: java.io.File,
    mediaType: String,
    contentUri: (java.io.File) -> Uri?,
    selfUpdateEnabled: Boolean,
    sdkInt: Int,
    canRequestPackageInstalls: () -> Boolean,
    dispatchGuard: AttachmentDispatchGuard?,
): OpenAttachmentResult =
    when {
        dispatchGuard?.allowsDispatch() == false -> OpenAttachmentResult.DestinationNotVisible
        mediaType == ANDROID_PACKAGE_MIME && !selfUpdateEnabled -> OpenAttachmentResult.InstallUnsupported
        requiresAndroidPackageInstallPermission(
            mediaType = mediaType,
            selfUpdateEnabled = selfUpdateEnabled,
            sdkInt = sdkInt,
            canRequestPackageInstalls = canRequestPackageInstalls,
        ) -> OpenAttachmentResult.InstallPermissionRequired
        else ->
            try {
                val uri = withContext(Dispatchers.IO) { contentUri(source) }
                if (uri == null) {
                    OpenAttachmentResult.MissingArtifact
                } else {
                    launchAttachmentIntent(context, uri, mediaType, dispatchGuard).also {
                        markOpenAttachmentDispatched(source, it)
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: SecurityException) {
                OpenAttachmentResult.SecurityFailure
            } catch (_: IllegalArgumentException) {
                OpenAttachmentResult.Error
            } catch (_: RuntimeException) {
                OpenAttachmentResult.Error
            }
    }

private fun launchAttachmentIntent(
    context: Context,
    uri: Uri,
    mediaType: String,
    dispatchGuard: AttachmentDispatchGuard?,
): OpenAttachmentResult {
    if (dispatchGuard?.allowsDispatch() == false) {
        return OpenAttachmentResult.DestinationNotVisible.also(dispatchGuard.onPlatformDispatchResult)
    }
    val intent = attachmentOpenIntent(uri, mediaType)
    dispatchGuard?.onPlatformDispatchStarted?.invoke()
    return (
        try {
            context.startActivity(intent)
            OpenAttachmentResult.Opened
        } catch (error: CancellationException) {
            throw error
        } catch (_: ActivityNotFoundException) {
            if (mediaType == ANDROID_PACKAGE_MIME) {
                OpenAttachmentResult.NoInstaller
            } else {
                OpenAttachmentResult.NoHandler
            }
        } catch (_: SecurityException) {
            // FileProvider grant rejected, or target activity has no permission
            // to access this URI for some reason. Surfacing this as a generic
            // error is more useful than crashing.
            OpenAttachmentResult.SecurityFailure
        } catch (_: IllegalArgumentException) {
            OpenAttachmentResult.Error
        } catch (_: RuntimeException) {
            OpenAttachmentResult.Error
        }
    ).also { dispatchGuard?.onPlatformDispatchResult?.invoke(it) }
}

internal fun attachmentOpenIntent(
    uri: Uri,
    mediaType: String,
): Intent =
    Intent(
        if (mediaType == ANDROID_PACKAGE_MIME) {
            Intent.ACTION_INSTALL_PACKAGE
        } else {
            Intent.ACTION_VIEW
        },
    ).apply {
        setDataAndType(uri, mediaType)
        clipData = ClipData.newRawUri("attachment", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

internal sealed interface AttachmentOpenClassification {
    data class Ready(
        val mediaType: String,
    ) : AttachmentOpenClassification

    data object UnsupportedAndroidPackage : AttachmentOpenClassification

    data object InvalidAndroidPackage : AttachmentOpenClassification
}

/** True when [fileName] carries a split-APK bundle extension after filename sanitization. */
internal fun isSplitAndroidPackageFileName(fileName: String): Boolean {
    val extension = sanitizedAttachmentExtension(fileName)
    return extension in SPLIT_ANDROID_PACKAGE_EXTENSIONS
}

/**
 * Identifies received attachments that must go through package classification
 * and verification: any APK MIME alias, any `.apk` filename regardless of
 * conflicting peer MIME, or any split-APK bundle extension (`.apks`, `.xapk`,
 * `.apkm`).
 */
internal fun isAndroidPackageOpenCandidate(
    mediaType: String,
    fileName: String,
): Boolean {
    val normalizedMime =
        mediaType
            .substringBefore(';')
            .trim()
            .lowercase(java.util.Locale.ROOT)
    val extension = sanitizedAttachmentExtension(fileName)
    return isAndroidPackageMime(normalizedMime) ||
        extension == ANDROID_PACKAGE_EXTENSION ||
        extension in SPLIT_ANDROID_PACKAGE_EXTENSIONS
}

/**
 * Resolve the MIME used for external dispatch only after the attachment has
 * been materialized and verified by the transfer pipeline. Any APK MIME alias
 * or sanitized `.apk` filename is classified as an Android package regardless
 * of conflicting peer-supplied MIME metadata, and requires archive manifest
 * validation. Split-APK bundle extensions (`.apks`, `.xapk`, `.apkm`) are
 * classified as unsupported so they never reach an external installer and
 * instead direct the user to Save.
 */
internal fun classifyAttachmentOpen(
    mediaType: String,
    fileName: String,
    selfUpdateEnabled: Boolean = true,
    isValidAndroidPackage: () -> Boolean,
): AttachmentOpenClassification {
    val normalizedMime =
        mediaType
            .substringBefore(';')
            .trim()
            .lowercase(java.util.Locale.ROOT)
    val openMime = normalizeDocumentMime(mediaType)
    val extension = sanitizedAttachmentExtension(fileName)
    return when {
        extension in SPLIT_ANDROID_PACKAGE_EXTENSIONS ->
            AttachmentOpenClassification.UnsupportedAndroidPackage
        isAndroidPackageMime(normalizedMime) || extension == ANDROID_PACKAGE_EXTENSION ->
            when {
                !selfUpdateEnabled -> AttachmentOpenClassification.UnsupportedAndroidPackage
                isValidAndroidPackage() -> AttachmentOpenClassification.Ready(ANDROID_PACKAGE_MIME)
                else -> AttachmentOpenClassification.InvalidAndroidPackage
            }
        // The cached copy is named from the sanitized name, so classify that name: an invisible character in the raw
        // name must not separate the checked extension from the one the opening app sees.
        isActiveContentExtension(extension) ->
            AttachmentOpenClassification.Ready(INERT_TEXT_MIME)
        isActiveContentMime(openMime) -> AttachmentOpenClassification.Ready(INERT_TEXT_MIME)
        else -> AttachmentOpenClassification.Ready(openMime)
    }
}

/** True when [normalizedMime] matches the canonical APK MIME type or one of its known aliases. */
private fun isAndroidPackageMime(normalizedMime: String): Boolean = normalizedMime in ANDROID_PACKAGE_MIMES

/** Extracts the lowercase extension from the sanitized display form of [fileName], or empty when absent. */
private fun sanitizedAttachmentExtension(fileName: String): String =
    safeDocumentDisplayName(fileName)
        .substringAfterLast('.', "")
        .lowercase(java.util.Locale.ROOT)

internal fun requiresAndroidPackageInstallPermission(
    mediaType: String,
    selfUpdateEnabled: Boolean,
    sdkInt: Int,
    canRequestPackageInstalls: () -> Boolean,
): Boolean =
    mediaType.equals(ANDROID_PACKAGE_MIME, ignoreCase = true) &&
        selfUpdateEnabled &&
        sdkInt >= Build.VERSION_CODES.O &&
        !canRequestPackageInstalls()
