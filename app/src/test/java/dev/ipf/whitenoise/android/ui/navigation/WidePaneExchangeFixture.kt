package dev.ipf.whitenoise.android.ui.navigation

import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.ScriptedConversationTimelineSubscription
import dev.ipf.whitenoise.android.state.timelinePage
import dev.ipf.whitenoise.android.state.timelineRecord

/** The incoming message of [wideExchangeFixture], long enough to reach the bubble's widest width. */
internal const val WIDE_EXCHANGE_INCOMING =
    "Landed early, so I walked over from the station. The café on the corner has the window table free, " +
        "and the bakery next door still has the cardamom buns you liked last time."

/** The outgoing reply of [wideExchangeFixture]. */
internal const val WIDE_EXCHANGE_OUTGOING =
    "Perfect, grab the window table. I'm about ten minutes out because the tram stopped twice, " +
        "but I'll bring the printed tickets and the map for tomorrow's walk."

/**
 * A shell fixture whose target chat holds a short exchange of long incoming and outgoing messages, so
 * wide-window layouts show where both kinds of bubble wrap and how far apart they sit.
 */
internal fun wideExchangeFixture(): ReturnFixture {
    val messages =
        listOf(
            false to "Are we still meeting at the café at noon?",
            true to "Yes, see you there.",
            false to WIDE_EXCHANGE_INCOMING,
            true to WIDE_EXCHANGE_OUTGOING,
        ).mapIndexed { index, (outgoing, text) ->
            val id = "%02x".format(index + 0xa0).repeat(32)
            val record = timelineRecord(id, EXCHANGE_START + index.toULong() * 90uL, text)
            if (outgoing) record.copy(direction = "sent", sender = ConversationTimelineTestIds.ACCOUNT_ID) else record
        }
    // The shell may open the conversation more than once while it settles; each open reads the same page.
    val page = timelinePage(*messages.toTypedArray())
    val fixture =
        ReturnFixture(timelineScripts = List(EXCHANGE_OPENS) { ScriptedConversationTimelineSubscription(page) })
    // Unit tests cannot encode npubs, so an unnamed sender would show an empty name row.
    fixture.appState.setContactNickname(ConversationTimelineTestIds.SENDER_ID, WIDE_EXCHANGE_SENDER)
    return fixture
}

/** The incoming sender's name in [wideExchangeFixture]. */
private const val WIDE_EXCHANGE_SENDER = "Maya"

private const val EXCHANGE_START = 1_765_000_000uL
private const val EXCHANGE_OPENS = 3
