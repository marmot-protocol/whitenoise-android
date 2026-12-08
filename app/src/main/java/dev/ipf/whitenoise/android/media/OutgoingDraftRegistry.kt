package dev.ipf.whitenoise.android.media

import java.util.concurrent.ConcurrentHashMap

/**
 * One [OutgoingDrafts] per account and conversation for the process's lifetime, the one place an outgoing domain is
 * made (#3373). Keeping it out of any controller or screen means a draft, and a collection send that outlives the
 * screen that started it, keeps its picks' drafts when the controller, the sender or the activity is replaced.
 */
internal class OutgoingDraftRegistry(
    private val retire: (MediaTrustDomain) -> Unit = {
        dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
            .retireDomain(it)
    },
) {
    private val conversations = ConcurrentHashMap<Pair<String, String>, OutgoingDrafts>()

    /** The domain [pick] of [account] in [conversation] decodes in, or single-use when either is unknown. */
    fun domain(
        account: String?,
        conversation: String,
        pick: String?,
    ): MediaTrustDomain =
        if (account.isNullOrEmpty() || pick.isNullOrEmpty()) {
            MediaTrustDomain.Unique
        } else {
            MediaTrustDomain.outgoing(account, conversation, drafts(account, conversation).draftOf(pick))
        }

    /**
     * Starts a send of [picks] in [conversation]. With [ownDraft], picks that belong to no draft yet, such as a
     * collection resumed after the process restarted, join a draft of their own instead of the composer's.
     */
    fun beginSend(
        account: String?,
        conversation: String,
        picks: Collection<String>,
        ownDraft: Boolean = false,
    ): OutgoingSend =
        if (account.isNullOrEmpty()) {
            OutgoingSend(null, emptySet())
        } else {
            drafts(account, conversation).let { owner -> OutgoingSend(owner, owner.beginSend(picks, ownDraft)) }
        }

    /** Ends a send [beginSend] started, retiring each of its drafts that nothing can still decode in. */
    fun endSend(send: OutgoingSend) {
        send.owner?.endSend(send.drafts)
    }

    /** Records the [picks] now in [conversation]'s composer. An empty composer of a forgotten one makes no entry. */
    fun retain(
        account: String?,
        conversation: String,
        picks: Set<String>,
    ) {
        if (account.isNullOrEmpty()) return
        val drafts = if (picks.isEmpty()) conversations[account to conversation] else drafts(account, conversation)
        drafts?.retain(picks)
    }

    /**
     * Drops every conversation of [account] once the account is signed out or wiped, so its entries do not outlive it.
     * Nothing of the account decodes after that, so no draft needs retiring.
     */
    fun forgetAccount(account: String) {
        conversations.keys.removeIf { (owner, _) -> owner == account }
    }

    /**
     * Drops [conversation]'s drafts once [account] has left it or been removed, so a long session does not keep an
     * entry for every chat it ever picked media in, and retires each of them. While a send of the conversation still
     * runs, its drafts stay, so a decode the send starts later cannot reach a draft begun after a rejoin; account
     * teardown drops them then.
     */
    fun forgetConversation(
        account: String,
        conversation: String,
    ) {
        var dropped: OutgoingDrafts? = null
        conversations.computeIfPresent(account to conversation) { _, drafts ->
            if (drafts.hasRunningSend()) {
                drafts
            } else {
                dropped = drafts
                null
            }
        }
        dropped?.retireAll()
    }

    /** How many conversations hold drafts, for the retention tests. */
    internal val conversationCount: Int get() = conversations.size

    /** [conversation]'s drafts for [account], made on first use with retirement into that conversation's domain. */
    private fun drafts(
        account: String,
        conversation: String,
    ): OutgoingDrafts =
        conversations.computeIfAbsent(account to conversation) {
            OutgoingDrafts { draft -> retire(MediaTrustDomain.outgoing(account, conversation, draft)) }
        }
}

/** A send in progress: the drafts it decodes in, which stay open until it is ended. */
internal class OutgoingSend(
    internal val owner: OutgoingDrafts?,
    internal val drafts: Set<String>,
)
