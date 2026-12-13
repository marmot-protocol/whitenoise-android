package dev.ipf.whitenoise.android.core

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.state.isTimelineMessageVisible
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Visible date span summarized in the pre-save confirmation and Markdown header. */
internal data class TranscriptVisibleRange(
    val messageCount: Int,
    val oldestTimestampSeconds: ULong?,
    val newestTimestampSeconds: ULong?,
)

/**
 * Renders a readable, text-only Markdown transcript for user-facing Chat Details export (#5161).
 *
 * Uses existing native message projections and visibility rules without fetching attachment bytes.
 */
object ConversationMarkdownTranscript {
    private val dateHeaderFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    private val exportedAtFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'", Locale.ROOT)
    private const val FILENAME_GROUP_PREFIX_LENGTH = 12
    private const val MAX_SLUG_LENGTH = 40
    private val markdownSpecialChars =
        setOf('\\', '`', '*', '_', '{', '}', '[', ']', '(', ')', '#', '|', '<', '>', '~', '!')

    /**
     * Keeps only messages visible to the active account: excludes Delete for Me hidden IDs, deleted
     * records, invalidated records, and messages removed by retention, sorted chronologically.
     */
    fun visibleMessages(
        messages: List<TimelineMessageRecordFfi>,
        hiddenIds: Set<String>,
        nowSeconds: ULong,
        isExpired: (TimelineMessageRecordFfi) -> Boolean = { defaultExpired(it, nowSeconds) },
    ): List<TimelineMessageRecordFfi> =
        messages
            .filter { record ->
                !record.deleted &&
                    record.invalidationStatus == null &&
                    isTimelineMessageVisible(record.messageIdHex, hiddenIds) &&
                    !isExpired(record)
            }.sortedWith(compareBy<TimelineMessageRecordFfi> { it.timelineAt }.thenBy { it.messageIdHex })

    /** Summarizes the chronological count and oldest/newest timestamps of [messages]. */
    internal fun visibleRange(messages: List<TimelineMessageRecordFfi>): TranscriptVisibleRange {
        if (messages.isEmpty()) return TranscriptVisibleRange(0, null, null)
        var oldest = messages.first().timelineAt
        var newest = oldest
        for (record in messages) {
            if (record.timelineAt < oldest) oldest = record.timelineAt
            if (record.timelineAt > newest) newest = record.timelineAt
        }
        return TranscriptVisibleRange(
            messageCount = messages.size,
            oldestTimestampSeconds = oldest,
            newestTimestampSeconds = newest,
        )
    }

    /** Formats [timestampSeconds] as a concise ISO date (`yyyy-MM-dd`) in [zoneId]. */
    fun formatDate(
        timestampSeconds: ULong,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): String = dateHeaderFormatter.format(instantOf(timestampSeconds).atZone(zoneId))

    /** Builds a clean, text-only Markdown document with sender names, dates, text, and attachment names. */
    @Suppress("LongParameterList")
    fun render(
        group: AppGroupRecordFfi,
        messages: List<TimelineMessageRecordFfi>,
        senderNames: Map<String, String> = emptyMap(),
        exportedAt: Instant = Instant.now(),
        zoneId: ZoneId = ZoneId.systemDefault(),
        selfAccountIdHex: String? = null,
        selfLabel: String = "You",
        groupTitleOverride: String? = null,
    ): String {
        val ordered =
            messages.sortedWith(
                compareBy<TimelineMessageRecordFfi> { it.timelineAt }.thenBy { it.messageIdHex },
            )
        val title =
            ProfileSanitizer.displayName(groupTitleOverride)
                ?: ProfileSanitizer.displayName(group.name)
                ?: IdentityFormatter.short(group.groupIdHex)
        val range = visibleRange(ordered)
        return buildString {
            append("# ").append(escapeMarkdownInline(title)).append('\n')
            append('\n')
            append("- Exported: ")
                .append(exportedAtFormatter.format(exportedAt.atZone(ZoneId.of("UTC"))))
                .append('\n')
            append("- Messages: ").append(range.messageCount).append('\n')
            if (range.oldestTimestampSeconds != null && range.newestTimestampSeconds != null) {
                val startDate = formatDate(range.oldestTimestampSeconds, zoneId)
                val endDate = formatDate(range.newestTimestampSeconds, zoneId)
                val span = if (startDate == endDate) startDate else "$startDate – $endDate"
                append("- Range: ").append(span).append('\n')
            }
            if (ordered.isEmpty()) return@buildString
            append('\n')
            append("---\n")
            appendMessageEntries(this, ordered, senderNames, zoneId, selfAccountIdHex, selfLabel)
        }
    }

    /** Encodes [markdown] as UTF-8 bytes for SAF output. */
    fun encodeMarkdown(markdown: String): ByteArray = markdown.toByteArray(StandardCharsets.UTF_8)

    /** Escapes inline Markdown punctuation and strips control/bidi characters for safe single-line labels. */
    fun escapeMarkdownInline(raw: String): String {
        val cleaned = sanitizeSingleLine(raw)
        if (cleaned.isEmpty()) return ""
        return buildString(cleaned.length) {
            for (ch in cleaned) {
                if (ch in markdownSpecialChars) append('\\')
                append(ch)
            }
        }
    }

    /** Builds a safe suggested `.md` filename for Android's CreateDocument picker. */
    fun suggestedFileName(
        group: AppGroupRecordFfi,
        titleOverride: String? = null,
    ): String {
        val rawTitle = ProfileSanitizer.displayName(titleOverride) ?: ProfileSanitizer.displayName(group.name)
        val slug =
            rawTitle
                ?.lowercase(Locale.ROOT)
                ?.replace(Regex("[^a-z0-9]+"), "-")
                ?.trim('-')
                ?.take(MAX_SLUG_LENGTH)
                ?.takeIf { it.isNotEmpty() }
        val suffix = slug ?: group.groupIdHex.take(FILENAME_GROUP_PREFIX_LENGTH).ifBlank { "chat" }
        return "white-noise-transcript-$suffix.md"
    }

    private fun appendMessageEntries(
        builder: StringBuilder,
        ordered: List<TimelineMessageRecordFfi>,
        senderNames: Map<String, String>,
        zoneId: ZoneId,
        selfAccountIdHex: String?,
        selfLabel: String,
    ) {
        var currentDay: String? = null
        for (record in ordered) {
            val zoned = instantOf(record.timelineAt).atZone(zoneId)
            val day = dateHeaderFormatter.format(zoned)
            if (day != currentDay) {
                builder.append("\n## $day\n")
                currentDay = day
            }
            val time = timeFormatter.format(zoned)
            val systemText =
                record.groupSystem
                    ?.text
                    ?.let(::sanitizeSingleLine)
                    ?.takeIf { it.isNotEmpty() }
            if (systemText != null) {
                builder.append("\n- *[$time] ${escapeMarkdownInline(systemText)}*\n")
            } else {
                appendRegularMessage(builder, record, time, senderNames, selfAccountIdHex, selfLabel)
            }
        }
    }

    private fun appendRegularMessage(
        builder: StringBuilder,
        record: TimelineMessageRecordFfi,
        time: String,
        senderNames: Map<String, String>,
        selfAccountIdHex: String?,
        selfLabel: String,
    ) {
        val sender = resolveSenderLabel(record, senderNames, selfAccountIdHex, selfLabel)
        val body = record.plaintext.trim()
        val attachments = attachmentLabels(record)
        if (body.isEmpty() && attachments.isEmpty()) return
        builder.append("\n**${escapeMarkdownInline(sender)}** ($time)\n")
        if (body.isNotEmpty()) {
            builder.append('\n')
            appendIsolatedMessageBody(builder, body)
            if (attachments.isNotEmpty()) builder.append('\n')
        }
        for (name in attachments) {
            builder.append("- Attachment: ${escapeMarkdownInline(name)}\n")
        }
    }
}

private data class CodeFenceLine(
    val char: Char,
    val length: Int,
    val canOpen: Boolean,
    val canClose: Boolean,
)

/**
 * Isolates a message body inside a CommonMark blockquote and explicitly closes any unterminated
 * code fence so later dates, sender headers, and attachments always render as top-level entries.
 */
private fun appendIsolatedMessageBody(
    builder: StringBuilder,
    body: String,
) {
    val normalized = body.replace("\r\n", "\n").replace('\r', '\n')
    var openFenceChar: Char? = null
    var openFenceLength = 0
    for (line in normalized.split('\n')) {
        if (line.isEmpty()) {
            builder.append(">\n")
        } else {
            builder.append("> ").append(line).append('\n')
        }
        val fence = parseCodeFenceLine(line)
        val closesOpen =
            fence != null &&
                fence.canClose &&
                openFenceChar == fence.char &&
                fence.length >= openFenceLength
        if (openFenceChar == null) {
            if (fence != null && fence.canOpen) {
                openFenceChar = fence.char
                openFenceLength = fence.length
            }
        } else if (closesOpen) {
            openFenceChar = null
            openFenceLength = 0
        }
    }
    if (openFenceChar != null) {
        builder.append("> ").append(openFenceChar.toString().repeat(openFenceLength)).append('\n')
    }
}

private fun parseCodeFenceLine(line: String): CodeFenceLine? {
    var index = 0
    while (index < line.length && index < MAX_FENCE_INDENT && line[index] == ' ') index++
    val marker = line.getOrNull(index)?.takeIf { it == '`' || it == '~' }
    var count = 0
    if (marker != null) {
        while (index + count < line.length && line[index + count] == marker) count++
    }
    if (marker == null || count < MIN_FENCE_LENGTH) return null
    val rest = line.substring(index + count)
    val canOpen = marker == '~' || !rest.contains('`')
    val canClose = rest.all { it == ' ' || it == '\t' }
    return CodeFenceLine(char = marker, length = count, canOpen = canOpen, canClose = canClose)
}

private const val MAX_FENCE_INDENT = 3
private const val MIN_FENCE_LENGTH = 3

private fun resolveSenderLabel(
    record: TimelineMessageRecordFfi,
    senderNames: Map<String, String>,
    selfAccountIdHex: String?,
    selfLabel: String,
): String {
    val normalized = record.sender.lowercase(Locale.ROOT)
    val sanitizedMapped = ProfileSanitizer.displayName(senderNames[normalized] ?: senderNames[record.sender])
    val isSelf =
        record.direction == "sent" ||
            (selfAccountIdHex != null && normalized == selfAccountIdHex.lowercase(Locale.ROOT))
    return when {
        sanitizedMapped != null -> sanitizedMapped
        isSelf -> selfLabel
        else -> IdentityFormatter.short(record.sender)
    }
}

private fun attachmentLabels(record: TimelineMessageRecordFfi): List<String> =
    MessageAttachments.acceptedReferences(record.media).map { ref ->
        sanitizeSingleLine(ref.fileName).ifEmpty {
            sanitizeSingleLine(ref.mediaType).ifEmpty { "attachment" }
        }
    }

private fun defaultExpired(
    record: TimelineMessageRecordFfi,
    nowSeconds: ULong,
): Boolean {
    val isSystem = MessageProjector.isGroupSystem(TimelineProjector.toAppMessageRecord(record))
    val expiresAt = record.retentionExpiresAt?.takeIf { it > 0uL }
    return !isSystem && expiresAt != null && expiresAt <= nowSeconds
}

private fun instantOf(timestampSeconds: ULong): Instant =
    requireNotNull(
        IdentityFormatter.instant(
            timestampSeconds.coerceAtMost(IdentityFormatter.MAX_DISPLAYABLE_EPOCH_SECONDS.toULong()),
        ),
    )

private fun sanitizeSingleLine(raw: String): String =
    ProfileSanitizer.displayName(raw)
        ?: raw
            .replace('\r', ' ')
            .replace('\n', ' ')
            .replace('\t', ' ')
            .trim()
