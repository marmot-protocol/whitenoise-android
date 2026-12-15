package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import dev.ipf.marmotkit.AttachmentKeepMediaFfi
import dev.ipf.marmotkit.AttachmentMigrationStateFfi
import dev.ipf.marmotkit.AttachmentStorageUsageFfi
import dev.ipf.whitenoise.android.audio.tts.TtsResolutionResult
import dev.ipf.whitenoise.android.core.nostr.sha256
import dev.ipf.whitenoise.android.core.nostr.toHex
import dev.ipf.whitenoise.android.ui.conversation.media.StagedUploadSource
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

/**
 * One named attachment queued for upload as part of an album. The bytes are pre-processed
 * plaintext; callers must apply any MIME-specific transforms before constructing this value.
 */
data class PendingAttachment(
    val plaintextBytes: ByteArray,
    val mediaType: String,
    val fileName: String,
    val dim: String? = null,
    val thumbhash: String? = null,
    val sourceFile: StagedUploadSource? = null,
    /** A file the composer's native draft already stores for this attachment, uploaded from there by id. */
    val draftFile: DraftStoredFile? = null,
    /**
     * The outgoing domain of the draft this attachment was sent from, where its pending preview and just-sent
     * thumbnail decode, or single-use when it came from no pick.
     */
    val outgoingDomain: dev.ipf.whitenoise.android.media.MediaTrustDomain =
        dev.ipf.whitenoise.android.media.MediaTrustDomain.Unique,
    val nativeDraftAttachmentId: String? = null,
    /**
     * The body the native draft holds under [nativeDraftAttachmentId], kept once send preparation replaced these
     * bytes: cleaned of metadata, or moved into a staged file. Null while the bytes are still the draft's own.
     */
    val nativeDraftBody: NativeDraftBody? = null,
    /** The stored row to settle after send preparation copied or cleaned its body into [sourceFile]. */
    val nativeDraftFileBody: DraftStoredFile? = null,
) {
    init {
        val representations = listOf(plaintextBytes.isNotEmpty(), sourceFile != null, draftFile != null)
        require(representations.count { it } <= 1) { "attachment must have one input representation" }
    }

    val byteCount: Long get() = sourceFile?.byteCount ?: draftFile?.byteCount ?: plaintextBytes.size.toLong()

    /** Whether the content lives in a file, a private snapshot or a stored draft file, rather than in memory. */
    val isFileBacked: Boolean get() = sourceFile != null || draftFile != null
    val hasContent: Boolean get() = byteCount > 0

    /**
     * Content held in memory, or null when it lives in a private staged file (or is empty).
     * Readers of a retained attachment fall back to native retention or download on null and
     * never treat a file-backed attachment's empty array as its content.
     */
    val inMemoryBytes: ByteArray? get() = plaintextBytes.takeIf { !isFileBacked && it.isNotEmpty() }

    /** Diagnostics must not include plaintext, document names or private snapshot paths. */
    override fun toString(): String = "PendingAttachment(byteCount=$byteCount, fileBacked=${sourceFile != null}, stored=${draftFile != null})"

    /** Compares attachment byte content rather than the backing array's identity. */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PendingAttachment) return false
        if (mediaType != other.mediaType) return false
        if (fileName != other.fileName) return false
        if (sourceFile != other.sourceFile) return false
        if (draftFile != other.draftFile) return false
        return plaintextBytes.contentEquals(other.plaintextBytes)
    }

    /** Produces a content-based hash consistent with [equals]. */
    override fun hashCode(): Int {
        var result = plaintextBytes.contentHashCode()
        result = 31 * result + mediaType.hashCode()
        result = 31 * result + fileName.hashCode()
        result = 31 * result + (sourceFile?.hashCode() ?: 0)
        result = 31 * result + (draftFile?.hashCode() ?: 0)
        return result
    }
}

/** The size and SHA-256 of an inline body as the native draft holds it. */
data class NativeDraftBody(
    val byteCount: Long,
    val sha256: String,
)

/**
 * The inline body the native draft holds for this attachment: the one remembered before a rewrite, else these bytes.
 * Null for an attachment the draft does not hold inline, and for one whose bytes left memory unremembered. Hashes the
 * bytes, so call off Main.
 */
internal fun PendingAttachment.nativeInlineBody(): NativeDraftBody? =
    when {
        nativeDraftAttachmentId == null || draftFile != null -> null
        nativeDraftBody != null -> nativeDraftBody
        plaintextBytes.isEmpty() -> null
        else -> NativeDraftBody(plaintextBytes.size.toLong(), sha256(plaintextBytes).toHex())
    }

/**
 * This attachment before send preparation replaces its bytes, remembering the body its native draft holds so the
 * draft's original can still be recognized and removed once the send is accepted. Call off Main.
 */
internal fun PendingAttachment.rememberingNativeDraftBody(): PendingAttachment =
    if (nativeDraftBody != null) this else copy(nativeDraftBody = nativeInlineBody())

/**
 * A large attachment the composer's native draft holds as a stored file: [attachmentId] names it in the draft and
 * [byteCount] is its plaintext size. A send that carries one uploads it from the draft's copy, never from the pick.
 */
data class DraftStoredFile(
    val attachmentId: String,
    val byteCount: Long,
)

/** MarmotKit's Keep media windows in days, used only to order them. */
private const val KEEP_ONE_YEAR_DAYS = 365
private const val KEEP_SIX_MONTHS_DAYS = 183
private const val KEEP_THIRTY_DAYS = 30

/** The account's Keep media window, in the order the picker lists it. */
internal enum class KeepMediaPeriod(
    val ffi: AttachmentKeepMediaFfi,
    val days: Int?,
) {
    Forever(AttachmentKeepMediaFfi.FOREVER, null),
    OneYear(AttachmentKeepMediaFfi.ONE_YEAR, KEEP_ONE_YEAR_DAYS),
    SixMonths(AttachmentKeepMediaFfi.SIX_MONTHS, KEEP_SIX_MONTHS_DAYS),
    ThirtyDays(AttachmentKeepMediaFfi.THIRTY_DAYS, KEEP_THIRTY_DAYS),
    ;

    /** True when switching from [current] to this window removes attachments, so the change needs a confirmation. */
    fun shortens(current: KeepMediaPeriod): Boolean = (days ?: Int.MAX_VALUE) < (current.days ?: Int.MAX_VALUE)

    companion object {
        /** Maps MarmotKit's stored setting onto the picker's choices. */
        fun from(ffi: AttachmentKeepMediaFfi): KeepMediaPeriod = entries.first { it.ffi == ffi }
    }
}

/** Ages offered by Remove older attachments, shortest first. */
internal enum class RemoveOlderAge(
    private val days: Long = 0,
    private val months: Long = 0,
    private val years: Long = 0,
) {
    OneWeek(days = 7),
    OneMonth(months = 1),
    ThreeMonths(months = 3),
    SixMonths(months = 6),
    OneYear(years = 1),
    ;

    /**
     * The start of the local day this age reaches back to, as the instant MarmotKit compares against. It is
     * captured once when the user picks an age, so the date the confirmation names is exactly the one removed.
     */
    fun cutoff(
        now: Instant,
        zone: ZoneId,
    ): Instant =
        ZonedDateTime
            .ofInstant(now, zone)
            .minusYears(years)
            .minusMonths(months)
            .minusDays(days)
            .toLocalDate()
            .atStartOfDay(zone)
            .toInstant()
}

/** A background change to how attachments are stored that the screen reports while it runs. */
internal enum class StorageMigration { Moving, Paused, Compacting }

/**
 * One account's storage figures in bytes. MarmotKit measures attachments, the account database and the picture
 * cache, and Android adds its own temporary decrypted copies. Every field is non-negative.
 */
internal data class StorageUsage(
    val attachmentBytes: Long,
    val attachmentCount: Long,
    val chatDataBytes: Long,
    val unusedDatabaseBytes: Long,
    val pictureCacheBytes: Long,
    val temporaryBytes: Long,
    val migration: StorageMigration? = null,
    val migrationBytes: Long = 0,
) {
    /** Everything White Noise holds for this account on the device, including temporary files all profiles share. */
    val totalBytes: Long
        get() = profileBytes + temporaryBytes

    /** What this profile alone holds on the device: every figure except the temporary files all profiles share. */
    val profileBytes: Long
        get() = attachmentBytes + chatDataBytes + unusedDatabaseBytes + pictureCacheBytes

    /** What Clear pictures and temporary files can return. */
    val clearableCacheBytes: Long get() = pictureCacheBytes + temporaryBytes

    companion object {
        /** Splits MarmotKit's figures into the categories the screen shows, saturating at zero. */
        fun from(
            ffi: AttachmentStorageUsageFfi,
            temporaryBytes: Long,
        ): StorageUsage {
            val legacy = ffi.legacyBytes.toSaturatedLong()
            val database = ffi.databaseBytes.toSaturatedLong()
            val free = ffi.databaseFreeBytes.toSaturatedLong()
            return StorageUsage(
                attachmentBytes = ffi.mediaBytes.toSaturatedLong().saturatedPlus(legacy),
                attachmentCount = ffi.attachmentCount.toSaturatedLong(),
                chatDataBytes = (database - free - legacy).coerceAtLeast(0),
                unusedDatabaseBytes = free,
                pictureCacheBytes = ffi.cacheBytes.toSaturatedLong(),
                temporaryBytes = temporaryBytes.coerceAtLeast(0),
                migration = ffi.migration.toStorageMigration(),
                migrationBytes = ffi.migrationBytes.toSaturatedLong(),
            )
        }
    }
}

/** One chat's retained attachments, content shared with another chat counts in each. */
internal data class ChatStorageEntry(
    val groupIdHex: String,
    val bytes: Long,
    val attachmentCount: Long,
)

/**
 * One retained attachment, as listed largest first. [receivedAtSeconds] is zero when unknown. [fileName] is the
 * sender-supplied name from the published descriptor, empty when there is none; show it only through
 * `storageDisplayName`, which strips anything that could spoof the row.
 */
internal data class StoredAttachment(
    val groupIdHex: String,
    val messageIdHex: String,
    val sourceMessageIdHex: String,
    val attachmentIndex: Int,
    val bytes: Long,
    val mediaType: String,
    val receivedAtSeconds: Long,
    val fileName: String = "",
) {
    /** Stable identity within one account, used for list keys and selection. */
    val key: String get() = "$groupIdHex|$messageIdHex|$sourceMessageIdHex|$attachmentIndex"
}

/** An opaque MarmotKit page cursor, whoever holds it closes it once the next page is read or the list is dropped. */
internal class StorageCursor(
    internal val handle: AutoCloseable,
) : AutoCloseable {
    /** Releases the native cursor. */
    override fun close() = handle.close()
}

/** One page of a largest-first list, [next] is null on the last page. */
internal data class StoragePage<T>(
    val items: List<T>,
    val next: StorageCursor?,
)

/** Maps a running, paused or compacting migration, finished or unneeded ones are null. */
private fun AttachmentMigrationStateFfi.toStorageMigration(): StorageMigration? =
    when (this) {
        AttachmentMigrationStateFfi.RUNNING -> StorageMigration.Moving
        AttachmentMigrationStateFfi.PAUSED -> StorageMigration.Paused
        AttachmentMigrationStateFfi.COMPACTING -> StorageMigration.Compacting
        AttachmentMigrationStateFfi.NOT_NEEDED, AttachmentMigrationStateFfi.COMPLETE -> null
    }

/** Converts a native byte count, clamping values beyond Long.MAX_VALUE. */
internal fun ULong.toSaturatedLong(): Long = if (this > Long.MAX_VALUE.toULong()) Long.MAX_VALUE else toLong()

/** Adds two non-negative counts, clamping at Long.MAX_VALUE. */
private fun Long.saturatedPlus(other: Long): Long = if (Long.MAX_VALUE - this < other) Long.MAX_VALUE else this + other

internal const val APP_LANGUAGE_PREFERENCES_NAME = "whitenoise"
internal const val APP_LANGUAGE_TAG_KEY = "language_tag"

internal fun persistedApplicationLanguageTag(context: Context): String =
    context
        .getSharedPreferences(APP_LANGUAGE_PREFERENCES_NAME, Context.MODE_PRIVATE)
        .getString(APP_LANGUAGE_TAG_KEY, null)
        .orEmpty()
        .trim()

internal fun applyApplicationLanguageTag(tag: String) {
    val normalized = tag.trim()
    if (AppCompatDelegate.getApplicationLocales().toLanguageTags() == normalized) return

    AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(normalized))
}

/** True while a language recheck is pending or the attached engine was checked for another device language. */
internal fun AppReadAloud.ttsVoiceCheckIsStale(): Boolean {
    val checked = ttsResolution?.takeIf { it.handle != null }?.checkedLanguage
    return ttsLanguageRecheckPending || (checked != null && checked.language != Locale.getDefault().language)
}

/**
 * True when a discovery after a device language change got no connection. A still-current engine is retained;
 * otherwise the discovered availability is published without a handle. The next start rechecks. Engines that need
 * the user's choice ([choiceRequired]) are not a failure: Read Aloud settings can offer the choice.
 */
internal fun AppReadAloud.languageRecheckFailed(
    replacement: TtsResolutionResult,
    choiceRequired: Boolean,
): Boolean = replacement.handle == null && !choiceRequired && ttsVoiceCheckIsStale()
