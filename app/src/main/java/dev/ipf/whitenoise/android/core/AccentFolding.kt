package dev.ipf.whitenoise.android.core

import java.text.Normalizer

/** Accents on Latin, Greek and Cyrillic letters. Vowel signs in scripts such as Hindi and Thai are not included. */
private val ACCENTS = Regex("[\\u0300-\\u036F]+")
private const val ASCII_UPPER_BOUND = 0x80

/**
 * [value] without accents, so a search for "jose" finds "José" and the other way round. Case is kept, because
 * lowercasing some letters makes them longer. Vowel signs and voicing marks that change a word in other scripts stay.
 */
internal fun withoutAccents(value: String): String =
    if (value.all { it.code < ASCII_UPPER_BOUND }) {
        value
    } else {
        val bare = ACCENTS.replace(Normalizer.normalize(value, Normalizer.Form.NFD), "")
        Normalizer.normalize(bare, Normalizer.Form.NFC)
    }

/**
 * The typed [query], trimmed and without accents, to look for in [withoutAccents] names. A query made only of accents
 * is kept as typed, because an empty needle would match every name.
 */
internal fun nameSearchNeedle(query: String): String {
    val trimmed = query.trim()
    return withoutAccents(trimmed).ifEmpty { trimmed }
}
