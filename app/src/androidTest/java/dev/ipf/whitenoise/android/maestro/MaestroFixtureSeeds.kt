package dev.ipf.whitenoise.android.maestro

import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.PollTypeFfi
import dev.ipf.marmotkit.PublicEventPreviewStateFfi
import dev.ipf.whitenoise.android.state.LoopbackNostrRelay
import dev.ipf.whitenoise.android.state.PublicEventFixtureBech32
import dev.ipf.whitenoise.android.state.PublicEventFixtureSigner
import dev.ipf.whitenoise.android.state.accountRelayLists
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

/** Stored fixture messages enter the real native timeline; no rendered rows or parsed content are fabricated. */
internal suspend fun seedMaestroFixtureMessages(
    native: Marmot,
    account: String,
    peer: String,
    group: String,
    fixture: String,
    relay: LoopbackNostrRelay,
) {
    requireMaestroSeedScenario(fixture)
    native.sendText(account, group, "Generated fixture message")
    if (fixture == "creation") {
        // Declare navigation metadata through MDK, publishing only via the existing loopback bootstrap.
        // This reserved hostname is not a functioning receiver and never proves network delivery.
        val declared = listOf("wss://maestro-inbox.example.invalid")
        val status = native.setAccountInboxRelays(account, declared, native.accountRelayLists(account).nip65.relays)
        check(status.inbox.relays.map { it.trimEnd('/') } == declared)
    }
    when (fixture) {
        "reactions" -> seedMaestroReactions(native, account, peer, group)
        "incoming" -> native.sendText(peer, group, "Generated incoming fixture message")
        "reader" -> native.sendText(account, group, maestroReaderMessage())
        "reader-article" -> seedMaestroArticleTranscript(native, relay, account, peer, group)
        "reader-post-send", "reader-short-unread" ->
            seedMaestroPostSendTranscript(native, account, peer, group, shortUnread = fixture == "reader-short-unread")
        "links" -> native.sendText(account, group, "Maestro link https://example.invalid/maestro")
        "poll-single", "poll-multiple", "poll-closed", "poll-unicode" ->
            native.createPoll(
                account,
                group,
                if (fixture == "poll-unicode") "Maestro ¿Qué comemos? 🍜" else "Maestro fixture poll",
                if (fixture == "poll-unicode") {
                    listOf("שלום עולם", "寿司", "Cafe\u0301")
                } else {
                    listOf("Maestro Tea", "Maestro Coffee", "Maestro Water")
                },
                if (fixture == "poll-multiple") PollTypeFfi.MULTIPLE_CHOICE else PollTypeFfi.SINGLE_CHOICE,
                if (fixture == "poll-closed") (System.currentTimeMillis() / 1_000L + 15L).toULong() else null,
            )
    }
}

/** Use the native preview resolver and actual received rows in a disposable, loopback-only chat. */
private suspend fun seedMaestroArticleTranscript(
    native: Marmot,
    relay: LoopbackNostrRelay,
    owner: String,
    peer: String,
    group: String,
) {
    val signer = PublicEventFixtureSigner("1".padStart(64, '0'))
    val articleKind = 30_023
    val identifier = "fixture-article-transcript"
    val reference = PublicEventFixtureBech32.naddr(articleKind, signer.pubkeyHex, identifier)
    val createdAt = System.currentTimeMillis() / 1_000L
    val profile = signer.sign(0, """{"name":"Fixture Article Author"}""", createdAt)
    val body =
        (1..18).joinToString("\n\n") { index ->
            "Example paragraph $index describes a generated article with no outside references."
        }
    val article =
        signer.sign(
            articleKind,
            body,
            createdAt,
            listOf(listOf("d", identifier), listOf("title", "Generated article for the chat viewport experiment")),
        )
    relay.seedEvents(listOf(profile, article))
    repeat(28) { index ->
        native.sendText(owner, group, "Generated transcript row ${index + 1} with enough text to wrap across the bubble.")
    }
    val olderTimestamp = readMaestroMessages(native, owner, group).maxOf { it.timelineAt }
    // Messages within the same second can have an event-ID tie-breaker, irrespective of send order.
    withTimeout(5_000L) {
        while ((System.currentTimeMillis() / 1_000L).toULong() <= olderTimestamp) delay(50L)
    }
    val quotedArticle = "> An example excerpt inside a quoted message.\n>\n> nostr:$reference"
    native.sendText(peer, group, quotedArticle)
    withTimeout(20_000L) {
        while (readMaestroMessages(native, owner, group).none { it.plaintext == quotedArticle }) {
            delay(100L)
        }
    }
    val newest = readMaestroMessages(native, owner, group).maxBy { it.timelineAt }
    check(newest.plaintext == quotedArticle && newest.timelineAt > olderTimestamp)
    val preview = native.resolvePublicEventPreview(owner, reference)
    check(preview.state == PublicEventPreviewStateFfi.PRESENT) { "Synthetic article did not resolve on the fixture relay" }
}

/** Places one tall incoming message or two short unread messages above scrollable history. */
private suspend fun seedMaestroPostSendTranscript(
    native: Marmot,
    owner: String,
    peer: String,
    group: String,
    shortUnread: Boolean,
) {
    repeat(18) { index ->
        native.sendText(owner, group, "Generated history row ${index + 1} has enough words to wrap across the bubble.")
    }
    val olderTimestamp = readMaestroMessages(native, owner, group).maxOf { it.timelineAt }
    withTimeout(5_000L) {
        while ((System.currentTimeMillis() / 1_000L).toULong() <= olderTimestamp) delay(50L)
    }
    if (shortUnread) {
        native.sendText(peer, group, "Generated first unread")
        withTimeout(20_000L) {
            while (readMaestroMessages(native, owner, group).none { it.plaintext == "Generated first unread" }) {
                delay(100L)
            }
        }
        val firstUnreadTimestamp = readMaestroMessages(native, owner, group).maxOf { it.timelineAt }
        withTimeout(5_000L) {
            while ((System.currentTimeMillis() / 1_000L).toULong() <= firstUnreadTimestamp) delay(50L)
        }
    }
    val incoming =
        if (shortUnread) "Generated latest unread" else buildString {
            appendLine("Generated tall incoming message")
            repeat(8) { index -> appendLine("Example line ${index + 1} adds text to the transcript.") }
            append("Generated incoming end")
        }
    native.sendText(peer, group, incoming)
    withTimeout(20_000L) {
        while (readMaestroMessages(native, owner, group).none { it.plaintext == incoming }) delay(100L)
    }
    check(readMaestroMessages(native, owner, group).maxBy { it.timelineAt }.plaintext == incoming)
}

/** Synthetic long Markdown forces the actual Read More route without fetching external content. */
private fun maestroReaderMessage(): String =
    buildString {
        appendLine("# Maestro reader heading")
        repeat(20) { index ->
            appendLine()
            appendLine("Maestro paragraph $index contains synthetic text for scrolling the expanded message.")
        }
        appendLine()
        appendLine("Maestro reader ending")
    }

/** Only named generated-account seeds may initialize this disposable native fixture. */
private fun requireMaestroSeedScenario(fixture: String) {
    require(
        fixture in
            listOf(
                "basic",
                "large-roster",
                "reader",
                "reader-article",
                "reader-post-send",
                "reader-short-unread",
                "links",
                "poll-single",
                "poll-multiple",
                "poll-closed",
                "poll-unicode",
                "consent",
                "notifications",
                "incoming",
                "reactions",
                "creation",
                "departed",
                "contacts",
                "share-invalid-owned",
                "share-invalid-http",
                "share-partial",
                "share-text",
                "share-external-document",
                "share-external-caption",
                "share-external-multiple",
                "share-external-duplicate",
                "share-external-expired-grant",
                "share-external-denied",
                "share-external-denied-caption",
                "share-external-empty",
                "share-external-empty-caption",
                "share-external-log",
                "share-external-calendar",
                "share-external-font",
                "share-external-model",
                "share-external-unknown",
                "share-external-mixed-types",
            ),
    )
}
