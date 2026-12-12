@file:Suppress("FunctionNaming")

package dev.ipf.whitenoise.android.ui.conversation.nostr

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.nostr.NostrEvent
import dev.ipf.whitenoise.android.ui.common.AppDivider
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseTopBar
import dev.ipf.whitenoise.android.ui.common.nativePageHeader
import dev.ipf.whitenoise.android.ui.theme.Dimens
import dev.ipf.whitenoise.android.ui.theme.Radii
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val NOSTR_EVENT_VIEW_DATA_TAG = "nostr-event-view-data"
internal const val NOSTR_EVENT_DATA_BODY_TAG = "nostr-event-data-body"
internal const val NOSTR_EVENT_COPY_JSON_TAG = "nostr-event-copy-json"

private const val RAW_CONTENT_CHUNK_CHARS = 2048
private val utcTimestampFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'", Locale.ROOT)

/**
 * Verified public event fields and exact accepted JSON carried into the in-app reader without another relay lookup.
 * All values are presented as inert text (#5160).
 */
internal data class NostrEventRawData(
    val eventIdHex: String,
    val pubkeyHex: String,
    val kind: Int,
    val createdAt: Long,
    val content: String,
    val tags: List<List<String>>,
    val signatureHex: String,
    val rawJson: String,
)

/** Captures the verified event fields alongside the complete accepted JSON object from MDK. */
internal fun NostrEvent.toRawData(rawJson: String = toJson()): NostrEventRawData =
    NostrEventRawData(
        eventIdHex = id,
        pubkeyHex = pubkey,
        kind = kind,
        createdAt = createdAt,
        content = content,
        tags = tags,
        signatureHex = sig,
        rawJson = rawJson,
    )

/** Formats [createdAtSeconds] as UTC timestamp paired with the raw Unix epoch seconds. */
internal fun formatEventCreatedAtUtc(createdAtSeconds: Long): String {
    val instant = createdAtSeconds.takeIf { it >= 0L }?.let { IdentityFormatter.instant(it.toULong()) }
    return if (instant != null) {
        val formatted = utcTimestampFormatter.format(instant.atZone(ZoneOffset.UTC))
        "$formatted ($createdAtSeconds)"
    } else {
        createdAtSeconds.toString()
    }
}

/** Formats one tag entry as literal JSON text so unknown tags and punctuation remain intact and inert. */
internal fun formatRawTagLine(tag: List<String>): String =
    tag.joinToString(
        separator = ",",
        prefix = "[",
        postfix = "]",
        transform = ::escapeJsonString,
    )

private fun escapeJsonString(value: String): String =
    buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else ->
                    if (ch < ' ') {
                        append("\\u%04x".format(Locale.ROOT, ch.code))
                    } else {
                        append(ch)
                    }
            }
        }
        append('"')
    }

/** Splits large accepted payloads into lazy-friendly chunks without truncating text or splitting surrogate pairs. */
internal fun chunkRawEventText(
    text: String,
    chunkChars: Int = RAW_CONTENT_CHUNK_CHARS,
): List<String> =
    when {
        text.isEmpty() -> emptyList()
        text.length <= chunkChars -> listOf(text)
        else ->
            buildList((text.length + chunkChars - 1) / chunkChars) {
                var index = 0
                while (index < text.length) {
                    var end = (index + chunkChars).coerceAtMost(text.length)
                    if (end < text.length && end > index + 1 && isSurrogateBoundary(text, end)) {
                        end -= 1
                    }
                    add(text.substring(index, end))
                    index = end
                }
            }
    }

private fun isSurrogateBoundary(
    text: String,
    index: Int,
): Boolean = Character.isHighSurrogate(text[index - 1]) && Character.isLowSurrogate(text[index])

/** Displays all verified Nostr event fields and tags as inert text with a Copy JSON action. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NostrEventRawDataView(
    rawData: NostrEventRawData,
    onBack: () -> Unit,
    onCopyJson: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxSize()) {
        WhiteNoiseTopBar(
            title = stringResource(R.string.nostr_event_data_title),
            onBack = onBack,
            modifier = Modifier.nativePageHeader(),
            actions = {
                TextButton(
                    onClick = onCopyJson,
                    modifier = Modifier.testTag(NOSTR_EVENT_COPY_JSON_TAG),
                ) {
                    Text(stringResource(R.string.nostr_event_copy_json))
                }
            },
        )
        AppDivider()
        RawEventDataList(rawData)
    }
}

@Composable
private fun RawEventDataList(rawData: NostrEventRawData) {
    val contentChunks = remember(rawData.eventIdHex, rawData.content) { chunkRawEventText(rawData.content) }
    val createdLabel = remember(rawData.createdAt) { formatEventCreatedAtUtc(rawData.createdAt) }
    val emptyLabel = stringResource(R.string.nostr_event_data_empty)
    WhiteNoiseLazyColumn(
        modifier = Modifier.fillMaxSize().testTag(NOSTR_EVENT_DATA_BODY_TAG),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = Dimens.spaceLg),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceMd),
    ) {
        item("field-id") { RawEventFieldCard(stringResource(R.string.nostr_event_data_id), rawData.eventIdHex) }
        item("field-author") {
            RawEventFieldCard(stringResource(R.string.nostr_event_data_author), rawData.pubkeyHex)
        }
        item("field-kind") {
            RawEventFieldCard(stringResource(R.string.nostr_event_data_kind), rawData.kind.toString())
        }
        item("field-created") {
            RawEventFieldCard(stringResource(R.string.nostr_event_data_created), createdLabel)
        }
        item("field-sig") {
            RawEventFieldCard(stringResource(R.string.nostr_event_data_signature), rawData.signatureHex)
        }
        item("section-content") { RawEventSectionHeading(stringResource(R.string.nostr_event_data_content)) }
        if (contentChunks.isEmpty()) {
            item("content-empty") { RawEventInertBlock(emptyLabel, muted = true, direction = TextDirection.Content) }
        } else {
            itemsIndexed(contentChunks, key = { index, _ -> "content-$index" }) { _, chunk ->
                RawEventInertBlock(chunk, direction = TextDirection.ContentOrLtr)
            }
        }
        item("section-tags") {
            RawEventSectionHeading(stringResource(R.string.nostr_event_data_tags, rawData.tags.size))
        }
        if (rawData.tags.isEmpty()) {
            item("tags-empty") { RawEventInertBlock(emptyLabel, muted = true, direction = TextDirection.Content) }
        } else {
            itemsIndexed(rawData.tags, key = { index, _ -> "tag-$index" }) { _, tag ->
                RawEventInertBlock(formatRawTagLine(tag))
            }
        }
    }
}

@Composable
private fun RawEventFieldCard(
    label: String,
    value: String,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(Dimens.spaceXs),
    ) {
        RawEventSectionHeading(label)
        RawEventInertBlock(value)
    }
}

@Composable
private fun RawEventSectionHeading(label: String) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun RawEventInertBlock(
    text: String,
    muted: Boolean = false,
    direction: TextDirection = TextDirection.Ltr,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(Radii.md),
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        Text(
            text = text,
            modifier = Modifier.padding(horizontal = Dimens.spaceMd, vertical = 10.dp),
            style =
                MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    textDirection = direction,
                ),
            color = if (muted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        )
    }
}
