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
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.TextStyle
import java.util.Locale

internal const val COMPOSER_TIMESTAMP_SHEET_TAG = "composer.timestamp.sheet"
internal const val COMPOSER_TIMESTAMP_PREVIEW_TAG = "composer.timestamp.preview"
internal const val COMPOSER_TIMESTAMP_TOKEN_TAG = "composer.timestamp.token"
internal const val COMPOSER_TIMESTAMP_DATE_BUTTON_TAG = "composer.timestamp.date"
internal const val COMPOSER_TIMESTAMP_TIME_BUTTON_TAG = "composer.timestamp.time"
internal const val COMPOSER_TIMESTAMP_DST_NOTE_TAG = "composer.timestamp.dst_note"
internal const val COMPOSER_TIMESTAMP_INSERT_TAG = "composer.timestamp.insert"
internal const val COMPOSER_TIMESTAMP_CANCEL_TAG = "composer.timestamp.cancel"

private const val STYLE_TAG_PREFIX = "composer.timestamp.style."

internal fun composerTimestampStyleTag(style: MarkdownTimestampStyleFfi): String = "$STYLE_TAG_PREFIX${style.code()}"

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

/** Resolved wall-clock instant and timezone metadata for one picked local date and time. */
internal data class ResolvedComposerTimestamp(
    val epochSeconds: Long,
    val zonedDateTime: ZonedDateTime,
    val dstAdjusted: Boolean,
    val zoneDisplayLabel: String,
)

/** Converts a local [date], [hour], and [minute] in [zoneId] into a canonical Unix timestamp. */
internal fun resolveComposerTimestamp(
    date: LocalDate,
    hour: Int,
    minute: Int,
    zoneId: ZoneId,
    locale: Locale = Locale.getDefault(),
): ResolvedComposerTimestamp {
    val safeHour = hour.coerceIn(0, 23)
    val safeMinute = minute.coerceIn(0, 59)
    val zoned = ZonedDateTime.of(date, LocalTime.of(safeHour, safeMinute), zoneId)
    val dstAdjusted =
        zoned.toLocalDate() != date ||
            zoned.toLocalTime().hour != safeHour ||
            zoned.toLocalTime().minute != safeMinute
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
    )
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

/** Holds open state, owning chat/account identity, and saved selection for one timestamp picker. */
internal class ComposerTimestampPickerSession {
    var open by mutableStateOf(false)
        private set
    var owner: ComposerTimestampOwner? = null
        private set
    var savedSelection: TextRange? = null
        private set

    fun open(
        currentOwner: ComposerTimestampOwner,
        selection: TextRange,
    ) {
        owner = currentOwner
        savedSelection = selection
        open = true
    }

    fun dismiss() {
        open = false
        owner = null
        savedSelection = null
    }

    /** Applies [token] only when the originating chat/account/runtime still owns an editable draft. */
    fun confirm(
        currentOwner: ComposerTimestampOwner,
        canEditDraft: () -> Boolean,
        token: String,
        currentDraft: TextFieldValue,
        applyDraft: (TextFieldValue) -> Unit,
    ): Boolean {
        val capturedOwner = owner
        val selection = savedSelection
        dismiss()
        val sameOwner = capturedOwner != null && capturedOwner == currentOwner
        if (!sameOwner || selection == null || !canEditDraft()) {
            return false
        }
        applyDraft(insertTimestampAtSelection(currentDraft, selection, token))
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
    applyDraft: (TextFieldValue) -> Unit,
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
                session.confirm(owner, canEditDraft, token, textState.valueState.value, applyDraft)
            },
        )
    }
    return remember(session, owner, textState) {
        {
            if (canEditDraft()) {
                session.open(owner, textState.valueState.value.selection)
            }
        }
    }
}
