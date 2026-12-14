@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.MarkdownTimestampStyleFfi
import dev.ipf.whitenoise.android.core.DateTimeDisplay
import dev.ipf.whitenoise.android.core.graphemeBoundaryAtOrAfter
import dev.ipf.whitenoise.android.core.graphemeBoundaryAtOrBefore
import dev.ipf.whitenoise.android.ui.code
import dev.ipf.whitenoise.android.ui.markdownTimestampAbsolute
import dev.ipf.whitenoise.android.ui.markdownTimestampLabel
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

internal const val COMPOSER_TIMESTAMP_SHEET_TAG = "composer.timestamp.sheet"
internal const val COMPOSER_TIMESTAMP_PREVIEW_TAG = "composer.timestamp.preview"
internal const val COMPOSER_TIMESTAMP_TOKEN_TAG = "composer.timestamp.token"
internal const val COMPOSER_TIMESTAMP_DATE_BUTTON_TAG = "composer.timestamp.date"
internal const val COMPOSER_TIMESTAMP_TIME_BUTTON_TAG = "composer.timestamp.time"
internal const val COMPOSER_TIMESTAMP_HOUR_INPUT_TAG = "composer.timestamp.hour_input"
internal const val COMPOSER_TIMESTAMP_MINUTE_INPUT_TAG = "composer.timestamp.minute_input"
internal const val COMPOSER_TIMESTAMP_AM_TAG = "composer.timestamp.am"
internal const val COMPOSER_TIMESTAMP_PM_TAG = "composer.timestamp.pm"
internal const val COMPOSER_TIMESTAMP_INVALID_TIME_TAG = "composer.timestamp.invalid_time"
internal const val COMPOSER_TIMESTAMP_OVERLAP_TAG = "composer.timestamp.overlap"
internal const val COMPOSER_TIMESTAMP_DST_NOTE_TAG = "composer.timestamp.dst_note"
internal const val COMPOSER_TIMESTAMP_INSERT_TAG = "composer.timestamp.insert"
internal const val COMPOSER_TIMESTAMP_CANCEL_TAG = "composer.timestamp.cancel"

private const val STYLE_TAG_PREFIX = "composer.timestamp.style."
private const val OVERLAP_TAG_PREFIX = "composer.timestamp.overlap."
private const val MAX_HOUR_24 = 23
private const val MIN_HOUR_12 = 1
private const val MAX_HOUR_12 = 12
private const val MAX_MINUTE = 59

internal fun composerTimestampStyleTag(style: MarkdownTimestampStyleFfi): String = "$STYLE_TAG_PREFIX${style.code()}"

internal fun composerTimestampOverlapOptionTag(offset: ZoneOffset): String = "$OVERLAP_TAG_PREFIX${offset.id}"

/** Validated 24-hour wall-clock time parsed from the picker's hour/minute input fields. */
internal data class ParsedComposerTime(
    val hour24: Int,
    val minute: Int,
)

/** Validates a single hour input string in either 24-hour (`0..23`) or 12-hour (`1..12`) mode. */
internal fun isValidComposerHourInput(
    hourText: String,
    is24Hour: Boolean,
): Boolean = parseBoundedDecimal(hourText, if (is24Hour) 0..MAX_HOUR_24 else MIN_HOUR_12..MAX_HOUR_12) != null

/** Validates a single minute input string (`0..59`). */
internal fun isValidComposerMinuteInput(text: String): Boolean = parseBoundedDecimal(text, 0..MAX_MINUTE) != null

/** Parses [hourText] and [minuteText], returning null whenever either field is empty or out of range. */
internal fun parseComposerTimeInput(
    hourText: String,
    minuteText: String,
    is24Hour: Boolean,
    isPm: Boolean,
): ParsedComposerTime? {
    val hour = parseBoundedDecimal(hourText, if (is24Hour) 0..MAX_HOUR_24 else MIN_HOUR_12..MAX_HOUR_12)
    val minute = parseBoundedDecimal(minuteText, 0..MAX_MINUTE)
    if (hour == null || minute == null) return null
    val hour24 =
        if (is24Hour) {
            hour
        } else {
            when {
                hour == MAX_HOUR_12 && !isPm -> 0
                hour == MAX_HOUR_12 && isPm -> MAX_HOUR_12
                isPm -> hour + MAX_HOUR_12
                else -> hour
            }
        }
    return ParsedComposerTime(hour24 = hour24, minute = minute)
}

private fun parseBoundedDecimal(
    raw: String,
    range: IntRange,
): Int? {
    val trimmed = raw.trim()
    val validDigits = trimmed.isNotEmpty() && trimmed.all { it in '0'..'9' }
    val parsed = if (validDigits) trimmed.toIntOrNull() else null
    return parsed?.takeIf { it in range }
}

internal val composerTimestampStyles: List<MarkdownTimestampStyleFfi> =
    listOf(
        MarkdownTimestampStyleFfi.SHORT_DATE_TIME,
        MarkdownTimestampStyleFfi.LONG_DATE_TIME,
        MarkdownTimestampStyleFfi.RELATIVE,
        MarkdownTimestampStyleFfi.SHORT_DATE,
        MarkdownTimestampStyleFfi.LONG_DATE,
        MarkdownTimestampStyleFfi.SHORT_TIME,
        MarkdownTimestampStyleFfi.LONG_TIME,
    )

/** Owning composer session identity captured when the date-and-time picker opens (#5159). */
internal data class ComposerTimestampOwner(
    val draftKey: Any?,
    val accountRef: String?,
    val groupIdHex: String?,
    val runtimeGeneration: Int?,
)

/** One valid UTC offset choice for a repeated local wall-clock time during a DST fall-back overlap. */
internal data class ComposerTimestampOffsetOption(
    val offset: ZoneOffset,
    val epochSeconds: Long,
    val label: String,
)

/** Resolved wall-clock instant and timezone metadata for one picked local date and time. */
internal data class ResolvedComposerTimestamp(
    val epochSeconds: Long,
    val zonedDateTime: ZonedDateTime,
    val dstAdjusted: Boolean,
    val zoneDisplayLabel: String,
    val overlapOptions: List<ComposerTimestampOffsetOption> = emptyList(),
)

/**
 * Converts a local [date], [hour], and [minute] in [zoneId] into a canonical Unix timestamp.
 * During a DST fall-back overlap, preserves [preferredOffset] when valid and returns both offset options.
 */
@Suppress("LongParameterList")
internal fun resolveComposerTimestamp(
    date: LocalDate,
    hour: Int,
    minute: Int,
    zoneId: ZoneId,
    locale: Locale = Locale.getDefault(),
    preferredOffset: ZoneOffset? = null,
): ResolvedComposerTimestamp {
    val safeHour = hour.coerceIn(0, MAX_HOUR_24)
    val safeMinute = minute.coerceIn(0, MAX_MINUTE)
    val localDateTime = LocalDateTime.of(date, LocalTime.of(safeHour, safeMinute))
    val validOffsets = zoneId.rules.getValidOffsets(localDateTime)
    val zoned =
        when {
            validOffsets.size > 1 -> {
                val chosen = preferredOffset?.takeIf { it in validOffsets } ?: validOffsets.first()
                ZonedDateTime.ofLocal(localDateTime, zoneId, chosen)
            }
            validOffsets.size == 1 -> ZonedDateTime.ofLocal(localDateTime, zoneId, validOffsets.first())
            else -> ZonedDateTime.of(localDateTime, zoneId)
        }
    val overlapOptions =
        if (validOffsets.size > 1) {
            validOffsets.map { offset ->
                val optionZoned = ZonedDateTime.ofLocal(localDateTime, zoneId, offset)
                ComposerTimestampOffsetOption(
                    offset = offset,
                    epochSeconds = optionZoned.toEpochSecond(),
                    label = formatOverlapOffsetLabel(optionZoned, locale),
                )
            }
        } else {
            emptyList()
        }
    val dstAdjusted = validOffsets.isEmpty()
    val shortZone = zoneId.getDisplayName(TextStyle.SHORT, locale)
    val zoneLabel =
        if (shortZone.equals(zoneId.id, ignoreCase = true)) {
            zoneId.id
        } else {
            "${zoneId.id} ($shortZone)"
        }
    return ResolvedComposerTimestamp(
        epochSeconds = zoned.toEpochSecond(),
        zonedDateTime = zoned,
        dstAdjusted = dstAdjusted,
        zoneDisplayLabel = zoneLabel,
        overlapOptions = overlapOptions,
    )
}

private fun formatOverlapOffsetLabel(
    zoned: ZonedDateTime,
    locale: Locale,
): String {
    val abbr = DateTimeFormatter.ofPattern("zzz", locale).format(zoned).trim()
    val offsetId = if (zoned.offset == ZoneOffset.UTC) "UTC" else "UTC${zoned.offset.id}"
    return if (abbr.isNotEmpty() && !abbr.contains(zoned.offset.id) && !abbr.equals(offsetId, ignoreCase = true)) {
        "$abbr ($offsetId)"
    } else {
        offsetId
    }
}

/** Renders the live preview label using the same formatter that message bubbles render. */
internal fun previewComposerTimestamp(
    epochSeconds: Long,
    style: MarkdownTimestampStyleFfi,
    locale: Locale = Locale.getDefault(),
    zoneId: ZoneId = ZoneId.systemDefault(),
    display: DateTimeDisplay = DateTimeDisplay.LocaleDefault,
    nowEpochSeconds: Long = Instant.now().epochSecond,
): String =
    if (style == MarkdownTimestampStyleFfi.RELATIVE) {
        markdownTimestampLabel(epochSeconds, style.code(), now = nowEpochSeconds, locale = locale)
    } else {
        markdownTimestampAbsolute(epochSeconds, style.code(), locale = locale, zone = zoneId, display = display)
    }

/**
 * Inserts [token] at [savedSelection] in [value], replacing any selected range while keeping
 * surrounding text intact and moving the caret immediately after the inserted token.
 */
internal fun insertTimestampAtSelection(
    value: TextFieldValue,
    savedSelection: TextRange,
    token: String,
): TextFieldValue {
    val text = value.text
    val rawStart = minOf(savedSelection.start, savedSelection.end).coerceIn(0, text.length)
    val rawEnd = maxOf(savedSelection.start, savedSelection.end).coerceIn(rawStart, text.length)
    val collapsed = rawStart == rawEnd
    val start =
        if (collapsed) {
            text.graphemeBoundaryAtOrAfter(rawStart)
        } else {
            text.graphemeBoundaryAtOrBefore(rawStart)
        }
    val end = if (collapsed) start else text.graphemeBoundaryAtOrAfter(rawEnd)
    val updated =
        buildString(text.length - (end - start) + token.length) {
            append(text, 0, start)
            append(token)
            append(text, end, text.length)
        }
    val caret = start + token.length
    return value.copy(text = updated, selection = TextRange(caret), composition = null)
}

/** Holds open state, owning chat/account identity, editor binding, and saved selection for one timestamp picker. */
internal class ComposerTimestampPickerSession {
    var open by mutableStateOf(false)
        private set
    var owner: ComposerTimestampOwner? = null
        private set
    var editorState: ComposerTextState? = null
        private set
    var editorContentRevision: Long? = null
        private set
    var savedSelection: TextRange? = null
        private set

    fun open(
        currentOwner: ComposerTimestampOwner,
        currentEditor: ComposerTextState,
    ) {
        owner = currentOwner
        editorState = currentEditor
        editorContentRevision = currentEditor.contentGeneration
        savedSelection = currentEditor.valueState.value.selection
        open = true
    }

    fun dismiss() {
        open = false
        owner = null
        editorState = null
        editorContentRevision = null
        savedSelection = null
    }

    /**
     * Applies [token] only when the originating chat/account/runtime, editor instance, and draft content
     * revision are still current, passing both the saved-selection baseline and proposed edit for mention repair.
     */
    fun confirm(
        currentOwner: ComposerTimestampOwner,
        canEditDraft: () -> Boolean,
        token: String,
        currentEditor: ComposerTextState,
        applyDraft: (oldValue: TextFieldValue, proposedValue: TextFieldValue) -> Unit,
    ): Boolean {
        val capturedOwner = owner
        val capturedEditor = editorState
        val capturedRevision = editorContentRevision
        val selection = savedSelection
        dismiss()
        val sameOwner = capturedOwner != null && capturedOwner == currentOwner
        val sameEditor = capturedEditor === currentEditor && capturedRevision == currentEditor.contentGeneration
        val validTarget = sameOwner && sameEditor && selection != null
        if (!validTarget || !canEditDraft()) {
            return false
        }
        val currentDraft = currentEditor.valueState.value
        val oldWithSavedSelection = currentDraft.copy(selection = selection)
        val proposed = insertTimestampAtSelection(currentDraft, selection, token)
        applyDraft(oldWithSavedSelection, proposed)
        return true
    }
}

/** Remembers and hosts the composer timestamp picker sheet, auto-closing if the chat or account changes. */
@Composable
@Suppress("LongParameterList")
internal fun rememberComposerTimestampPicker(
    draftKey: Any?,
    draftAccountRef: String?,
    draftGroupIdHex: String?,
    runtimeGeneration: Int?,
    canEditDraft: () -> Boolean,
    textState: ComposerTextState,
    applyDraft: (oldValue: TextFieldValue, proposedValue: TextFieldValue) -> Unit,
): () -> Unit {
    val owner = ComposerTimestampOwner(draftKey, draftAccountRef, draftGroupIdHex, runtimeGeneration)
    val session = remember { ComposerTimestampPickerSession() }
    LaunchedEffect(owner) {
        if (session.open && session.owner != owner) session.dismiss()
    }
    if (session.open) {
        ComposerTimestampPickerSheet(
            onDismiss = session::dismiss,
            onInsert = { token ->
                session.confirm(owner, canEditDraft, token, textState, applyDraft)
            },
        )
    }
    return remember(session, owner, textState) {
        {
            if (canEditDraft()) {
                session.open(owner, textState)
            }
        }
    }
}
