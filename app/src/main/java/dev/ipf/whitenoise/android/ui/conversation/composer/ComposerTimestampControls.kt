@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.composer

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTextField
import dev.ipf.whitenoise.android.ui.theme.Radii
import java.text.DateFormatSymbols
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Locale

private const val HOURS_PER_HALF_DAY = 12
private const val HOUR_12_MODULUS_OFFSET = 11

/** Holds editable hour/minute [TextFieldState]s and AM/PM state for the timestamp picker's time inputs. */
internal class ComposerTimeInputState(
    initialHour: String,
    initialMinute: String,
    initialPm: Boolean,
    val is24Hour: Boolean,
) {
    val hourState = TextFieldState(initialHour)
    val minuteState = TextFieldState(initialMinute)
    var isPm by mutableStateOf(initialPm)

    val hourText: String get() = hourState.text.toString()
    val minuteText: String get() = minuteState.text.toString()
    val hourValid: Boolean get() = isValidComposerHourInput(hourText, is24Hour)
    val minuteValid: Boolean get() = isValidComposerMinuteInput(minuteText)
    val parsedTime: ParsedComposerTime? get() = parseComposerTimeInput(hourText, minuteText, is24Hour, isPm)
}

@Composable
internal fun rememberComposerTimeInputState(
    initialDateTime: ZonedDateTime,
    is24Hour: Boolean,
): ComposerTimeInputState =
    remember(initialDateTime, is24Hour) {
        val initialHour =
            if (is24Hour) {
                initialDateTime.hour
            } else {
                ((initialDateTime.hour + HOUR_12_MODULUS_OFFSET) % HOURS_PER_HALF_DAY) + 1
            }
        ComposerTimeInputState(
            initialHour = String.format(Locale.ROOT, "%02d", initialHour),
            initialMinute = String.format(Locale.ROOT, "%02d", initialDateTime.minute),
            initialPm = initialDateTime.hour >= HOURS_PER_HALF_DAY,
            is24Hour = is24Hour,
        )
    }

/**
 * Validated White Noise hour/minute inputs (and localized AM/PM toggle in 12-hour mode) whose validity
 * directly gates the timestamp preview and Insert action (#5159).
 */
@Composable
internal fun ComposerTimeInputSection(
    timeInput: ComposerTimeInputState,
    locale: Locale,
) {
    val invalidLabel = stringResource(R.string.composer_timestamp_invalid_time)
    val hourValid = timeInput.hourValid
    val minuteValid = timeInput.minuteValid
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WhiteNoiseTextField(
                state = timeInput.hourState,
                label = { Text(stringResource(R.string.composer_timestamp_hour_label)) },
                errorMessage = if (hourValid) null else invalidLabel,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                lineLimits = TextFieldLineLimits.SingleLine,
                modifier = Modifier.weight(1f).testTag(COMPOSER_TIMESTAMP_HOUR_INPUT_TAG),
            )
            Text(
                text = ":",
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            WhiteNoiseTextField(
                state = timeInput.minuteState,
                label = { Text(stringResource(R.string.composer_timestamp_minute_label)) },
                errorMessage = if (minuteValid) null else invalidLabel,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                lineLimits = TextFieldLineLimits.SingleLine,
                modifier = Modifier.weight(1f).testTag(COMPOSER_TIMESTAMP_MINUTE_INPUT_TAG),
            )
        }
        if (!timeInput.is24Hour) {
            ComposerAmPmSelector(
                isPm = timeInput.isPm,
                locale = locale,
                onPmChange = { timeInput.isPm = it },
            )
        }
        if (!hourValid || !minuteValid) {
            Text(
                text = invalidLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag(COMPOSER_TIMESTAMP_INVALID_TIME_TAG),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ComposerAmPmSelector(
    isPm: Boolean,
    locale: Locale,
    onPmChange: (Boolean) -> Unit,
) {
    val amPm = remember(locale) { DateFormatSymbols.getInstance(locale).amPmStrings }
    val amLabel = amPm.getOrNull(0).orEmpty().ifBlank { "AM" }
    val pmLabel = amPm.getOrNull(1).orEmpty().ifBlank { "PM" }
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        SegmentedButton(
            selected = !isPm,
            onClick = { onPmChange(false) },
            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
            modifier = Modifier.heightIn(min = 48.dp).testTag(COMPOSER_TIMESTAMP_AM_TAG),
        ) {
            Text(amLabel)
        }
        SegmentedButton(
            selected = isPm,
            onClick = { onPmChange(true) },
            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
            modifier = Modifier.heightIn(min = 48.dp).testTag(COMPOSER_TIMESTAMP_PM_TAG),
        ) {
            Text(pmLabel)
        }
    }
}

/** Lets the user choose between the two valid UTC offsets for a repeated DST fall-back wall-clock time. */
@Composable
internal fun TimestampOverlapOffsetSection(
    options: List<ComposerTimestampOffsetOption>,
    selectedOffset: ZoneOffset,
    onSelectOffset: (ZoneOffset) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().selectableGroup().testTag(COMPOSER_TIMESTAMP_OVERLAP_TAG),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = stringResource(R.string.composer_timestamp_overlap_heading),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 4.dp).semantics { heading() },
        )
        options.forEach { option ->
            val selected = option.offset == selectedOffset
            Surface(
                selected = selected,
                onClick = { onSelectOffset(option.offset) },
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag(composerTimestampOverlapOptionTag(option.offset))
                        .semantics(mergeDescendants = true) { role = Role.RadioButton },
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
                    Text(
                        text = option.label,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                }
            }
        }
    }
}
