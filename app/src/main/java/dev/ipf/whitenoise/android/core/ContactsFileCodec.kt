package dev.ipf.whitenoise.android.core

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Locale

internal const val CONTACTS_FILE_MAX_BYTES = 2 * 1024 * 1024
internal const val CONTACTS_FILE_MAX_ROWS = 10_000
internal const val CONTACTS_CSV_HEADER = "name,npub,nickname,blocked"

private const val MAX_JSON_NESTING_DEPTH = 16
private const val MAX_INFORMATIONAL_FIELD_LENGTH = 64
private const val READ_BUFFER_BYTES = 8 * 1024
private val KEY_COLUMN_NAMES = listOf("npub", "pubkey", "public_key")

/** Supported portable contact file formats matching White Noise Linux's schema (#5162). */
internal enum class ContactsFileFormat(
    val mimeType: String,
    val defaultFileName: String,
) {
    Csv(mimeType = "text/csv", defaultFileName = "white-noise-contacts.csv"),
    Json(mimeType = "application/json", defaultFileName = "white-noise-contacts.json"),
}

/** One parsed row from a contacts file; names, nicknames, and block state are strictly informational. */
internal data class ContactsFileRow(
    val rowNumber: Int,
    val rawKey: String?,
    val informationalName: String? = null,
    val informationalNickname: String? = null,
    val informationalBlocked: Boolean? = null,
)

/** Outcome of reading and parsing a user-selected contacts file within strict size and syntax bounds. */
internal sealed interface ContactsFileParseResult {
    data class Parsed(
        val format: ContactsFileFormat,
        val rows: List<ContactsFileRow>,
    ) : ContactsFileParseResult

    data object FileTooLarge : ContactsFileParseResult

    data object InvalidFormat : ContactsFileParseResult
}

/**
 * Codec for White Noise Linux's CSV and JSON contact schemas (#5162).
 *
 * Exports emit only canonical follow `npub` values with empty `name`, empty `nickname`, and `blocked = false`
 * so no private contact details ever leave the device. Imports read the public-key column or field within strict
 * byte, nesting, and row bounds while treating incoming names, nicknames, and block flags as informational only.
 */
internal object ContactsFileCodec {
    /** Reads at most [maxBytes] bytes from [stream], returning null when the stream exceeds the cap. */
    fun readBoundedBytes(
        stream: InputStream,
        maxBytes: Int = CONTACTS_FILE_MAX_BYTES,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    /** Encodes [npubs] in the Linux CSV schema (`name,npub,nickname,blocked`) with no private fields. */
    fun encodeCsv(npubs: List<String>): String =
        buildString {
            append(CONTACTS_CSV_HEADER)
            append('\n')
            for (npub in npubs) {
                append("\"\",\"")
                append(escapeCsvField(npub))
                append("\",\"\",false\n")
            }
        }

    /** Encodes [npubs] in the Linux 2-space JSON array schema with empty names/nicknames and `blocked = false`. */
    fun encodeJson(npubs: List<String>): String {
        if (npubs.isEmpty()) return "[]\n"
        return buildString {
            append("[\n")
            npubs.forEachIndexed { index, npub ->
                append("  {\n")
                append("    \"name\": \"\",\n")
                append("    \"npub\": ")
                append(JSONObject.quote(npub))
                append(",\n")
                append("    \"nickname\": \"\",\n")
                append("    \"blocked\": false\n")
                append(if (index == npubs.lastIndex) "  }\n" else "  },\n")
            }
            append("]\n")
        }
    }

    /** Parses a CSV or JSON contacts payload, rejecting oversized, binary, malformed, or schema-less files. */
    fun parse(
        bytes: ByteArray,
        maxBytes: Int = CONTACTS_FILE_MAX_BYTES,
        maxRows: Int = CONTACTS_FILE_MAX_ROWS,
    ): ContactsFileParseResult =
        if (bytes.size > maxBytes) {
            ContactsFileParseResult.FileTooLarge
        } else {
            val text = decodeStrictUtf8(bytes)?.removePrefix("\uFEFF")
            when (text?.firstOrNull { !it.isWhitespace() }) {
                null, '{' -> ContactsFileParseResult.InvalidFormat
                '[' -> parseJson(text, maxRows)
                else -> parseCsv(text, maxRows)
            }
        }

    private fun decodeStrictUtf8(bytes: ByteArray): String? =
        try {
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }

    private fun parseJson(
        text: String,
        maxRows: Int,
    ): ContactsFileParseResult {
        val array = parseTopLevelJsonArray(text)
        return when {
            array == null -> ContactsFileParseResult.InvalidFormat
            array.length() > maxRows -> ContactsFileParseResult.FileTooLarge
            else -> {
                val rows =
                    List(array.length()) { index ->
                        parseJsonRow(rowNumber = index + 1, entry = array.opt(index))
                    }
                ContactsFileParseResult.Parsed(ContactsFileFormat.Json, rows)
            }
        }
    }

    private fun parseTopLevelJsonArray(text: String): JSONArray? =
        if (!withinJsonDepthLimit(text, MAX_JSON_NESTING_DEPTH)) {
            null
        } else {
            try {
                val tokener = JSONTokener(text)
                val parsed = tokener.nextValue() as? JSONArray
                if (parsed != null && tokener.nextClean() == '\u0000') parsed else null
            } catch (_: JSONException) {
                null
            }
        }

    private fun parseJsonRow(
        rowNumber: Int,
        entry: Any?,
    ): ContactsFileRow {
        val obj = entry as? JSONObject ?: return ContactsFileRow(rowNumber = rowNumber, rawKey = null)
        val rawKey = KEY_COLUMN_NAMES.firstNotNullOfOrNull { key -> obj.optStringOrNull(key) }
        return ContactsFileRow(
            rowNumber = rowNumber,
            rawKey = rawKey,
            informationalName = sanitizeInformationalField(obj.optStringOrNull("name")),
            informationalNickname = sanitizeInformationalField(obj.optStringOrNull("nickname")),
            informationalBlocked = obj.opt("blocked") as? Boolean,
        )
    }

    private fun parseCsv(
        text: String,
        maxRows: Int,
    ): ContactsFileParseResult {
        val records = CsvRecordReader(text, maxRows + 1).readAll()
        return when {
            records == null -> ContactsFileParseResult.InvalidFormat
            records.exceededRowLimit -> ContactsFileParseResult.FileTooLarge
            else -> mapCsvRecords(records.rows, maxRows)
        }
    }

    private fun mapCsvRecords(
        rawRows: List<List<String>>,
        maxRows: Int,
    ): ContactsFileParseResult {
        val nonBlank = rawRows.filter { record -> record.any { it.isNotBlank() } }
        val header = nonBlank.firstOrNull()
        val columns =
            header
                ?.mapIndexed { index, name -> name.trim().lowercase(Locale.ROOT) to index }
                ?.associateBy({ it.first }, { it.second })
                .orEmpty()
        val keyIndex = KEY_COLUMN_NAMES.firstNotNullOfOrNull(columns::get)
        val dataRows = nonBlank.drop(1)
        return when {
            keyIndex == null -> ContactsFileParseResult.InvalidFormat
            dataRows.size > maxRows -> ContactsFileParseResult.FileTooLarge
            else -> {
                val nameIndex = columns["name"]
                val nicknameIndex = columns["nickname"]
                val blockedIndex = columns["blocked"]
                val parsed =
                    dataRows.mapIndexed { index, record ->
                        ContactsFileRow(
                            rowNumber = index + 2,
                            rawKey = record.getOrNull(keyIndex),
                            informationalName = sanitizeInformationalField(nameIndex?.let(record::getOrNull)),
                            informationalNickname = sanitizeInformationalField(nicknameIndex?.let(record::getOrNull)),
                            informationalBlocked = parseInformationalBoolean(blockedIndex?.let(record::getOrNull)),
                        )
                    }
                ContactsFileParseResult.Parsed(ContactsFileFormat.Csv, parsed)
            }
        }
    }
}

private data class CsvRecordsResult(
    val rows: List<List<String>>,
    val exceededRowLimit: Boolean,
)

/** RFC 4180 CSV parser supporting quoted fields, doubled quotes, and CRLF/LF/CR endings. */
private class CsvRecordReader(
    private val text: String,
    private val maxRecords: Int,
) {
    private val rows = ArrayList<List<String>>()
    private var currentRow = ArrayList<String>()
    private val field = StringBuilder()
    private var inQuotes = false
    private var closedQuote = false
    private var fieldStarted = false
    private var index = 0
    private var exceeded = false

    fun readAll(): CsvRecordsResult? {
        var valid = true
        while (index < text.length && valid && !exceeded) {
            valid = step(text[index])
            index++
        }
        val canCommit = valid && !exceeded && !inQuotes
        if (canCommit && hasPendingRow()) commitRow()
        return when {
            !valid || inQuotes -> null
            exceeded -> CsvRecordsResult(emptyList(), exceededRowLimit = true)
            else -> CsvRecordsResult(rows, exceededRowLimit = false)
        }
    }

    private fun hasPendingRow(): Boolean = fieldStarted || currentRow.isNotEmpty() || closedQuote

    private fun step(ch: Char): Boolean =
        when {
            inQuotes -> stepQuoted(ch)
            closedQuote -> stepAfterQuote(ch)
            else -> stepUnquoted(ch)
        }

    private fun stepQuoted(ch: Char): Boolean {
        if (ch == '"') {
            if (index + 1 < text.length && text[index + 1] == '"') {
                field.append('"')
                index++
            } else {
                inQuotes = false
                closedQuote = true
            }
        } else {
            field.append(ch)
        }
        return true
    }

    private fun stepAfterQuote(ch: Char): Boolean =
        when (ch) {
            ',' -> {
                commitField()
                true
            }
            '\r', '\n' -> {
                consumeLineBreak(ch)
                commitRow()
                true
            }
            else -> false
        }

    private fun stepUnquoted(ch: Char): Boolean =
        when {
            ch == '"' && !fieldStarted -> {
                inQuotes = true
                fieldStarted = true
                true
            }
            ch == '"' -> false
            ch == ',' -> {
                commitField()
                true
            }
            ch == '\r' || ch == '\n' -> {
                consumeLineBreak(ch)
                commitRow()
                true
            }
            else -> {
                field.append(ch)
                fieldStarted = true
                true
            }
        }

    private fun consumeLineBreak(ch: Char) {
        if (ch == '\r' && index + 1 < text.length && text[index + 1] == '\n') index++
    }

    private fun commitField() {
        currentRow.add(field.toString())
        field.clear()
        closedQuote = false
        fieldStarted = false
    }

    private fun commitRow() {
        currentRow.add(field.toString())
        field.clear()
        rows.add(currentRow)
        if (rows.size > maxRecords) exceeded = true
        currentRow = ArrayList()
        closedQuote = false
        fieldStarted = false
    }
}

private fun escapeCsvField(value: String): String = value.replace("\"", "\"\"")

private fun JSONObject.optStringOrNull(key: String): String? = opt(key) as? String

private fun parseInformationalBoolean(raw: String?): Boolean? =
    when (raw?.trim()?.lowercase(Locale.ROOT)) {
        "true" -> true
        "false" -> false
        else -> null
    }

private fun sanitizeInformationalField(raw: String?): String? {
    val cleaned =
        raw
            ?.replace('\r', ' ')
            ?.replace('\n', ' ')
            ?.filterNot { it.isISOControl() }
            ?.trim()
            ?.take(MAX_INFORMATIONAL_FIELD_LENGTH)
    return cleaned?.takeIf(String::isNotBlank)
}

/** Rejects comments, single-quoted strings, unbalanced brackets, and deep nesting before [JSONTokener] parses. */
private fun withinJsonDepthLimit(
    text: String,
    maxDepth: Int,
): Boolean {
    var depth = 0
    var inString = false
    var escaped = false
    var valid = true
    var index = 0
    while (valid && index < text.length) {
        val ch = text[index++]
        if (inString) {
            val wasEscaped = escaped
            escaped = !wasEscaped && ch == '\\'
            if (!wasEscaped && ch == '"') inString = false
        } else {
            when (ch) {
                '"' -> inString = true
                '/', '#', '\'' -> valid = false
                '[', '{' -> valid = ++depth <= maxDepth
                ']', '}' -> valid = --depth >= 0
            }
        }
    }
    return valid && !inString && depth == 0
}
