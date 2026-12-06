package dev.ipf.whitenoise.android.ui.common

import android.icu.number.NumberFormatter
import android.icu.number.Precision
import android.icu.util.MeasureUnit
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/** Whole bytes, then the abbreviated units Android's own size formatter uses, each 1,000 times the one before. */
private val FileSizeUnits =
    listOf(
        MeasureUnit.BYTE,
        MeasureUnit.KILOBYTE,
        MeasureUnit.MEGABYTE,
        MeasureUnit.GIGABYTE,
        MeasureUnit.TERABYTE,
        MeasureUnit.PETABYTE,
    )

private val FileSizeStep = BigDecimal(1_000)

/**
 * [bytes] in [locale]'s digits and units, in the decimal steps the settings screens use: whole bytes are spelled out
 * ("900 bytes"), larger sizes keep one decimal in the abbreviated unit ("1.5 MB", "1,5 Mo"). [rounding] picks the
 * shown decimal, and the unit is chosen after rounding, so a size never reads "1,000.0 kB". The whole unsigned range
 * is representable. The label is isolated so its number and unit keep their order inside text of either direction.
 */
internal fun formatFileSize(
    bytes: ULong,
    locale: Locale,
    rounding: RoundingMode = RoundingMode.HALF_EVEN,
): String {
    var amount = BigDecimal(bytes.toString())
    var unit = 0
    while (unit < FileSizeUnits.lastIndex && amount.setScale(fractionDigits(unit), rounding) >= FileSizeStep) {
        amount = amount.divide(FileSizeStep)
        unit++
    }
    val formatted =
        NumberFormatter
            .withLocale(locale)
            .unit(FileSizeUnits[unit])
            .unitWidth(if (unit == 0) NumberFormatter.UnitWidth.FULL_NAME else NumberFormatter.UnitWidth.SHORT)
            .precision(Precision.fixedFraction(fractionDigits(unit)))
            .roundingMode(rounding)
            .format(amount)
    return "⁨$formatted⁩"
}

/** Bytes are whole, every larger unit shows one decimal. */
private fun fractionDigits(unit: Int): Int = if (unit == 0) 0 else 1
