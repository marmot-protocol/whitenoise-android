package dev.ipf.whitenoise.android.media.pdf

import java.util.Locale

private val EMPTY_LITERAL = ascii("()")

private val EMPTY_HEX = ascii("<>")

/** The metadata kind of one document-information dictionary [key]. */
internal fun infoField(key: String): PdfMetadataField =
    when (key) {
        "Author" -> PdfMetadataField.Author
        "Title", "Subject", "Keywords" -> PdfMetadataField.Description
        "Creator", "Producer" -> PdfMetadataField.Software
        "CreationDate", "ModDate" -> PdfMetadataField.Dates
        else -> PdfMetadataField.Other
    }

private val TRAPPED_STATES = setOf("true", "false", "unknown")

/**
 * Empties every string in a document-information dictionary [dict], however deeply nested, by overwriting it with
 * `()` or `<>` and spaces. A value written as a name, which could carry an author or app, becomes `()` and spaces
 * too. Keys, `/Trapped`'s state in any letter case and the dictionary's length stay. [edit] receives each overwrite;
 * each indirect reference is added to [references], once per use, for the caller to empty.
 */
internal fun blankInfoStrings(
    dict: PdfDict,
    fields: MutableSet<PdfMetadataField>,
    references: MutableList<PdfRef>,
    edit: (Int, ByteArray) -> Unit,
): Boolean =
    dict.entries.all { (key, value) ->
        (key == "Trapped" && (value as? PdfName)?.name?.lowercase(Locale.ROOT) in TRAPPED_STATES) ||
            blankValue(value, infoField(key), fields, references, edit)
    }

private fun blankValue(
    value: PdfValue,
    field: PdfMetadataField,
    fields: MutableSet<PdfMetadataField>,
    references: MutableList<PdfRef>,
    edit: (Int, ByteArray) -> Unit,
): Boolean =
    when (value) {
        is PdfString -> {
            if (!value.isEmpty) {
                fields += field
                edit(value.start, blankString(value))
            }
            true
        }
        is PdfRef -> references.add(value)
        is PdfArray -> value.items.all { blankValue(it, field, fields, references, edit) }
        is PdfDict -> value.entries.all { (_, nested) -> blankValue(nested, field, fields, references, edit) }
        is PdfName -> {
            if (value.name.isNotEmpty()) {
                fields += field
                edit(value.start, blankName(value))
            }
            true
        }
        else -> true
    }

/** An empty literal string padded with spaces to the length of a non-empty name, which is at least two bytes. */
private fun blankName(value: PdfName): ByteArray {
    val padding = value.end - value.start - EMPTY_LITERAL.size
    return EMPTY_LITERAL + ByteArray(padding) { ' '.code.toByte() }
}

/** An empty string of the same kind as [value], padded with spaces to its length. */
internal fun blankString(value: PdfString): ByteArray {
    val empty = if (value.hex) EMPTY_HEX else EMPTY_LITERAL
    return empty + ByteArray(value.end - value.start - empty.size) { ' '.code.toByte() }
}
