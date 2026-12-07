package dev.ipf.whitenoise.android.ui.conversation.media

import android.icu.number.NumberFormatter
import android.icu.number.Precision
import android.icu.util.MeasureUnit
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/** Whole bytes, then the abbreviated units Android's own size formatter uses, each 1,000 times the one before. */
private val ProgressSizeUnits =
    listOf(
        MeasureUnit.BYTE,
        MeasureUnit.KILOBYTE,
        MeasureUnit.MEGABYTE,
        MeasureUnit.GIGABYTE,
        MeasureUnit.TERABYTE,
        MeasureUnit.PETABYTE,
    )

private val ProgressSizeStep = BigDecimal(1_000)

/**
 * A transfer's byte count in [locale]'s digits and units: whole bytes are spelled out ("900 bytes"), larger counts keep
 * one decimal in the abbreviated unit ("1.5 MB", "1,5 Mo"). It rounds down, so progress never reads as further along
 * than it is, and the whole unsigned native range is representable. The label is isolated so its number and unit keep
 * their order inside text of either direction.
 */
internal fun formatAttachmentProgressSize(
    bytes: ULong,
    locale: Locale,
): String {
    var amount = BigDecimal(bytes.toString())
    var unit = 0
    while (amount >= ProgressSizeStep && unit < ProgressSizeUnits.lastIndex) {
        amount = amount.divide(ProgressSizeStep)
        unit++
    }
    val formatted =
        NumberFormatter
            .withLocale(locale)
            .unit(ProgressSizeUnits[unit])
            .unitWidth(if (unit == 0) NumberFormatter.UnitWidth.FULL_NAME else NumberFormatter.UnitWidth.SHORT)
            .precision(Precision.fixedFraction(fractionDigits(unit)))
            .roundingMode(RoundingMode.DOWN)
            .format(amount)
    return "\u2068$formatted\u2069"
}

/** Bytes are whole, every larger unit shows one decimal. */
private fun fractionDigits(unit: Int): Int = if (unit == 0) 0 else 1
