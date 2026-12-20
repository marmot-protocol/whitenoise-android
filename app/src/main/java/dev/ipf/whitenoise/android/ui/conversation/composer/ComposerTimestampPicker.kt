@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import android.text.format.DateFormat
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DatePicker
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.marmotkit.MarkdownTimestampStyleFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.DateTimeDisplay
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.ui.code
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCompactButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.currentDateTimeDisplay
import dev.ipf.whitenoise.android.ui.common.fadingVerticalScroll
import dev.ipf.whitenoise.android.ui.common.whiteNoiseDatePickerColors
import dev.ipf.whitenoise.android.ui.markdownTimestampToken
import dev.ipf.whitenoise.android.ui.theme.Radii
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.FormatStyle
import java.util.Locale

private const val MILLIS_PER_DAY = 86_400_000L

/** Material 3 modal sheet for picking a local date, time, and timestamp display style (#5159). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("LongParameterList")
internal fun ComposerTimestampPickerSheet(
    onDismiss: () -> Unit,
    onInsert: (String) -> Unit,
    zoneId: ZoneId = ZoneId.systemDefault(),
    initialDateTime: ZonedDateTime = ZonedDateTime.now(zoneId).withSecond(0).withNano(0),
    nowEpochSeconds: Long = Instant.now().epochSecond,
    locale: Locale = Locale.getDefault(),
    display: DateTimeDisplay = currentDateTimeDisplay(),
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    WhiteNoiseModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        ComposerTimestampPickerContent(
            onDismiss = onDismiss,
            onInsert = onInsert,
            zoneId = zoneId,
            initialDateTime = initialDateTime,
            nowEpochSeconds = nowEpochSeconds,
            locale = locale,
            display = display,
        )
    }
}

/** Resolves the selected local date and time to the Markdown token shown in the preview. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("LongParameterList")
internal fun ComposerTimestampPickerContent(
    onDismiss: () -> Unit,
    onInsert: (String) -> Unit,
    zoneId: ZoneId = ZoneId.systemDefault(),
    initialDateTime: ZonedDateTime = ZonedDateTime.now(zoneId).withSecond(0).withNano(0),
    nowEpochSeconds: Long = Instant.now().epochSecond,
    locale: Locale = Locale.getDefault(),
    display: DateTimeDisplay = currentDateTimeDisplay(),
) {
    val context = LocalContext.current
    val is24Hour = display.use24Hour ?: DateFormat.is24HourFormat(context)
    val initialDateMillis = initialDateTime.toLocalDate().toEpochDay() * MILLIS_PER_DAY
    val datePickerState = rememberDatePickerState(initialSelectedDateMillis = initialDateMillis)
    val timeInput = rememberComposerTimeInputState(initialDateTime, is24Hour)
    var preferredOffset by remember(initialDateTime, zoneId) { mutableStateOf<ZoneOffset?>(initialDateTime.offset) }
    var selectedStyle by remember { mutableStateOf(MarkdownTimestampStyleFfi.SHORT_DATE_TIME) }
    var expandedEditor by remember { mutableStateOf(TimestampEditorPane.None) }
    val pickedDate =
        datePickerState.selectedDateMillis?.let { millis ->
            LocalDate.ofEpochDay(Math.floorDiv(millis, MILLIS_PER_DAY))
        } ?: initialDateTime.toLocalDate()
    val parsedTime = timeInput.parsedTime
    val resolved =
        remember(pickedDate, parsedTime, zoneId, locale, preferredOffset) {
            parsedTime?.let { time ->
                resolveComposerTimestamp(pickedDate, time.hour24, time.minute, zoneId, locale, preferredOffset)
            }
        }
    val token = resolved?.let { markdownTimestampToken(it.epochSeconds, selectedStyle.code()) }
    ComposerTimestampPickerBody(
        resolved = resolved,
        pickedDate = pickedDate,
        selectedStyle = selectedStyle,
        token = token,
        expandedEditor = expandedEditor,
        locale = locale,
        zoneId = zoneId,
        display = display,
        nowEpochSeconds = nowEpochSeconds,
        onToggleEditor = { pane ->
            expandedEditor = if (expandedEditor == pane) TimestampEditorPane.None else pane
        },
        onSelectOffset = { preferredOffset = it },
        onSelectStyle = { selectedStyle = it },
        datePicker = {
            DatePicker(
                state = datePickerState,
                title = null,
                headline = null,
                showModeToggle = false,
                colors = whiteNoiseDatePickerColors(),
            )
        },
        timePicker = { ComposerTimeInputSection(timeInput = timeInput, locale = locale) },
        onCancel = onDismiss,
        onInsert = { if (token != null) onInsert(token) },
    )
}

@Composable
@Suppress("LongParameterList")
private fun ComposerTimestampPickerBody(
    resolved: ResolvedComposerTimestamp?,
    pickedDate: LocalDate,
    selectedStyle: MarkdownTimestampStyleFfi,
    token: String?,
    expandedEditor: TimestampEditorPane,
    locale: Locale,
    zoneId: ZoneId,
    display: DateTimeDisplay,
    nowEpochSeconds: Long,
    onToggleEditor: (TimestampEditorPane) -> Unit,
    onSelectOffset: (ZoneOffset) -> Unit,
    onSelectStyle: (MarkdownTimestampStyleFfi) -> Unit,
    datePicker: @Composable () -> Unit,
    timePicker: @Composable () -> Unit,
    onCancel: () -> Unit,
    onInsert: () -> Unit,
) {
    val zoneLabel =
        resolved?.zoneDisplayLabel ?: resolveComposerTimestamp(pickedDate, 0, 0, zoneId, locale).zoneDisplayLabel
    val preview =
        resolved?.let {
            previewComposerTimestamp(it.epochSeconds, selectedStyle, locale, zoneId, display, nowEpochSeconds)
        }
    val shortTime =
        resolved?.let {
            previewComposerTimestamp(
                it.epochSeconds,
                MarkdownTimestampStyleFfi.SHORT_TIME,
                locale,
                zoneId,
                display,
                nowEpochSeconds,
            )
        } ?: stringResource(R.string.composer_timestamp_invalid_time)
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .fadingVerticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp)
                .testTag(COMPOSER_TIMESTAMP_SHEET_TAG),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        TimestampPickerHeader(zoneLabel)
        TimestampPreviewCard(preview, token, resolved?.dstAdjusted == true, shortTime)
        TimestampDateTimeSection(
            pickedDate,
            shortTime,
            locale,
            display,
            expandedEditor,
            onToggleEditor,
            datePicker,
            timePicker,
        )
        if (resolved != null && resolved.overlapOptions.size > 1) {
            TimestampOverlapOffsetSection(resolved.overlapOptions, resolved.zonedDateTime.offset, onSelectOffset)
        }
        TimestampStyleSection(
            resolved?.epochSeconds,
            selectedStyle,
            onSelectStyle,
            locale,
            zoneId,
            display,
            nowEpochSeconds,
        )
        TimestampPickerActionRow(resolved != null && token != null, onCancel, onInsert)
        Spacer(Modifier.height(8.dp))
    }
}

private enum class TimestampEditorPane { None, Date, Time }

@Composable
private fun TimestampPickerHeader(zoneDisplayLabel: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = stringResource(R.string.composer_timestamp_picker_title),
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.semantics { heading() },
        )
        Text(
            text = stringResource(R.string.composer_timestamp_timezone_note, zoneDisplayLabel),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TimestampPreviewCard(
    preview: String?,
    token: String?,
    dstAdjusted: Boolean,
    adjustedTimeLabel: String,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radii.lg),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.composer_timestamp_preview_heading),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { heading() },
            )
            if (preview != null && token != null) {
                Text(
                    text = preview,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag(COMPOSER_TIMESTAMP_PREVIEW_TAG),
                )
                Text(
                    text = token,
                    style =
                        MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            textDirection = TextDirection.Ltr,
                        ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag(COMPOSER_TIMESTAMP_TOKEN_TAG),
                )
                if (dstAdjusted) {
                    Text(
                        text = stringResource(R.string.composer_timestamp_dst_adjusted, adjustedTimeLabel),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag(COMPOSER_TIMESTAMP_DST_NOTE_TAG),
                    )
                }
            } else {
                Text(
                    text = stringResource(R.string.composer_timestamp_invalid_time),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag(COMPOSER_TIMESTAMP_PREVIEW_TAG),
                )
            }
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun TimestampDateTimeSection(
    pickedDate: LocalDate,
    timeLabel: String,
    locale: Locale,
    display: DateTimeDisplay,
    expandedEditor: TimestampEditorPane,
    onToggleEditor: (TimestampEditorPane) -> Unit,
    datePicker: @Composable () -> Unit,
    timePicker: @Composable () -> Unit,
) {
    val dateLabel = IdentityFormatter.date(pickedDate, locale, display.dateFormat, FormatStyle.MEDIUM)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TimestampFieldTrigger(
            label = stringResource(R.string.composer_timestamp_date_label),
            value = dateLabel,
            actionDescription = stringResource(R.string.composer_timestamp_change_date),
            iconRes = R.drawable.ic_calendar_month,
            selected = expandedEditor == TimestampEditorPane.Date,
            tag = COMPOSER_TIMESTAMP_DATE_BUTTON_TAG,
            onClick = { onToggleEditor(TimestampEditorPane.Date) },
        )
        if (expandedEditor == TimestampEditorPane.Date) {
            datePicker()
        }
        TimestampFieldTrigger(
            label = stringResource(R.string.composer_timestamp_time_label),
            value = timeLabel,
            actionDescription = stringResource(R.string.composer_timestamp_change_time),
            iconRes = R.drawable.ic_schedule,
            selected = expandedEditor == TimestampEditorPane.Time,
            tag = COMPOSER_TIMESTAMP_TIME_BUTTON_TAG,
            onClick = { onToggleEditor(TimestampEditorPane.Time) },
        )
        if (expandedEditor == TimestampEditorPane.Time) {
            timePicker()
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun TimestampFieldTrigger(
    label: String,
    value: String,
    actionDescription: String,
    @DrawableRes iconRes: Int,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    val border =
        if (selected) {
            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary)
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        }
    Surface(
        onClick = onClick,
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .testTag(tag)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = "$label: $value. $actionDescription"
                },
        shape = RoundedCornerShape(Radii.md),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = border,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
    }
}

@Composable
@Suppress("LongParameterList")
private fun TimestampStyleSection(
    resolvedEpochSeconds: Long?,
    selectedStyle: MarkdownTimestampStyleFfi,
    onSelectStyle: (MarkdownTimestampStyleFfi) -> Unit,
    locale: Locale,
    zoneId: ZoneId,
    display: DateTimeDisplay,
    nowEpochSeconds: Long,
) {
    Column(
        modifier = Modifier.fillMaxWidth().selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.composer_timestamp_style_heading),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 4.dp).semantics { heading() },
        )
        composerTimestampStyles.forEach { style ->
            val example =
                resolvedEpochSeconds?.let { epoch ->
                    previewComposerTimestamp(epoch, style, locale, zoneId, display, nowEpochSeconds)
                } ?: "—"
            TimestampStyleRow(
                title = stringResource(style.labelRes()),
                example = example,
                selected = style == selectedStyle,
                tag = composerTimestampStyleTag(style),
                onClick = { onSelectStyle(style) },
            )
        }
    }
}

@Composable
private fun TimestampStyleRow(
    title: String,
    example: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    Surface(
        selected = selected,
        onClick = onClick,
        modifier =
            Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .testTag(tag)
                .semantics(mergeDescendants = true) {
                    role = Role.RadioButton
                    stateDescription = example
                },
        shape = RoundedCornerShape(Radii.md),
        color =
            if (selected) {
                MaterialTheme.colorScheme.surfaceContainerHighest
            } else {
                MaterialTheme.colorScheme.surface
            },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    text = example,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Keeps Insert disabled until the selected date and time can produce a timestamp. */
@Composable
private fun TimestampPickerActionRow(
    insertEnabled: Boolean,
    onCancel: () -> Unit,
    onInsert: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(
            onClick = onCancel,
            modifier = Modifier.heightIn(min = 48.dp).testTag(COMPOSER_TIMESTAMP_CANCEL_TAG),
        ) {
            Text(stringResource(R.string.cancel))
        }
        WhiteNoiseCompactButton(
            onClick = onInsert,
            enabled = insertEnabled,
            modifier = Modifier.heightIn(min = 48.dp).testTag(COMPOSER_TIMESTAMP_INSERT_TAG),
        ) {
            Text(stringResource(R.string.composer_timestamp_insert))
        }
    }
}

@StringRes
private fun MarkdownTimestampStyleFfi.labelRes(): Int =
    when (this) {
        MarkdownTimestampStyleFfi.SHORT_DATE_TIME -> R.string.composer_timestamp_style_short_date_time
        MarkdownTimestampStyleFfi.LONG_DATE_TIME -> R.string.composer_timestamp_style_long_date_time
        MarkdownTimestampStyleFfi.RELATIVE -> R.string.composer_timestamp_style_relative
        MarkdownTimestampStyleFfi.SHORT_DATE -> R.string.composer_timestamp_style_short_date
        MarkdownTimestampStyleFfi.LONG_DATE -> R.string.composer_timestamp_style_long_date
        MarkdownTimestampStyleFfi.SHORT_TIME -> R.string.composer_timestamp_style_short_time
        MarkdownTimestampStyleFfi.LONG_TIME -> R.string.composer_timestamp_style_long_time
        MarkdownTimestampStyleFfi.COMPACT_DATE_TIME,
        MarkdownTimestampStyleFfi.COMPACT_DATE_TIME_SECONDS,
        -> R.string.composer_timestamp_style_short_date_time
    }
