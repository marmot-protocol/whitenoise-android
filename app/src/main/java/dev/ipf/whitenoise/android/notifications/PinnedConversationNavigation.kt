package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.Intent
import android.net.Uri
import dev.ipf.whitenoise.android.MainActivity

/** Launcher intents carry revocable credentials for one exact account and conversation incarnation. */
internal object PinnedConversationNavigation {
    const val ACTION_OPEN = "dev.ipf.whitenoise.android.OPEN_PINNED_CONVERSATION"
    const val ACTION_PINNED = "dev.ipf.whitenoise.android.CONVERSATION_PINNED"
    private const val SCHEME = "whitenoise-pinned"

    /** Uses an explicit app component; no message content, notification token or unbound fallback is carried. */
    fun intent(
        context: Context,
        capability: PinnedConversationCapability,
    ): Intent =
        Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN
            data = uri(context, capability)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }

    /** The unique platform ID binds the callback to this incarnation, never a later recreated pin. */
    fun callbackIntent(
        context: Context,
        capability: PinnedConversationCapability,
    ): Intent =
        Intent(context, PinnedConversationPinReceiver::class.java).apply {
            action = ACTION_PINNED
            data = uri(context, capability)
        }

    /**
     * Accepts only install-keyed launcher URIs (unforgeable without the install secret) or still-valid pre-upgrade
     * legacy pinned shortcuts whose credentials match private verifiers (#5135).
     */
    fun capability(
        intent: Intent?,
        context: Context? = null,
    ): PinnedConversationCapability? =
        runCatching {
            parseCapabilityWithPath(intent)
                ?.takeIf { (path, capability) -> matchesAuthenticPath(path, capability, context) }
                ?.second
        }.getOrNull()

    /**
     * Recognizes app-owned launcher entries by their stored [ACTION_OPEN] action and matching shortcut ID (keyed or
     * pre-upgrade legacy) without requiring live credentials, so launcher refresh can redact and disable pins revoked
     * before a failed local delete (#5135). Validates the launcher ID and URI path independently against the IDs for
     * the same capability because an in-place update of a legacy pin keeps its legacy launcher ID while upgrading its
     * intent URI to the keyed path. Never use for inbound Activity taps.
     */
    fun launcherInventoryCapability(
        intent: Intent?,
        shortcutId: String,
        context: Context,
    ): PinnedConversationCapability? =
        runCatching {
            intent
                ?.takeIf { it.action == ACTION_OPEN }
                ?.let(::parseCapabilityWithPath)
                ?.takeIf { (path, capability) ->
                    val validIds = setOfNotNull(capability.keyedShortcutIdOrNull(context), capability.legacyShortcutId)
                    shortcutId in validIds && validIds.any { path == "/$it" }
                }?.second
        }.getOrNull()

    private fun parseCapabilityWithPath(intent: Intent?): Pair<String?, PinnedConversationCapability>? =
        runCatching {
            val data = intent?.data?.takeIf(::hasExpectedLocation) ?: return@runCatching null
            val account = data.getQueryParameter("account")?.takeIf(String::isNotBlank) ?: return@runCatching null
            val group = data.getQueryParameter("group")?.takeIf(String::isNotBlank) ?: return@runCatching null
            val accountToken =
                data.getQueryParameter("account_token")?.takeIf(String::isNotBlank) ?: return@runCatching null
            val groupToken =
                data.getQueryParameter("group_token")?.takeIf(String::isNotBlank) ?: return@runCatching null
            data.path to PinnedConversationCapability(account, group, accountToken, groupToken)
        }.getOrNull()

    private fun hasExpectedLocation(data: Uri): Boolean {
        if (data.scheme != SCHEME || data.host != "conversation") return false
        return data.fragment.isNullOrEmpty()
    }

    private fun matchesAuthenticPath(
        path: String?,
        capability: PinnedConversationCapability,
        context: Context?,
    ): Boolean {
        val keyedPath = capability.keyedShortcutIdOrNull(context)?.let { "/$it" }
        if (keyedPath != null && path == keyedPath) return true
        return context != null &&
            path == "/${capability.legacyShortcutId}" &&
            PinnedConversationTokens.create(context).isValid(capability)
    }

    /**
     * Parses a pinned-shortcut tap. Bare, malformed, or forged intents without an authentic capability URI are
     * ignored (`null`) so external callers cannot disrupt active conversations or pending routes; an authentic
     * install-keyed capability that is revoked, or any valid capability arriving while locked, falls back to root.
     */
    fun target(
        context: Context,
        intent: Intent?,
        activeAccountRef: String?,
        locked: Boolean,
    ): NotificationTarget? {
        val capability = intent?.takeIf { it.action == ACTION_OPEN }?.let { capability(it, context) } ?: return null
        return if (!locked && PinnedConversationTokens.create(context).isValid(capability)) {
            NotificationTarget(
                capability.accountRef,
                capability.groupIdHex,
                null,
                NotificationTargetKind.MESSAGE,
                shortcutCapability = capability,
            )
        } else {
            NotificationTarget(activeAccountRef.orEmpty(), "", null, NotificationTargetKind.CHAT_LIST)
        }
    }

    /** Never reconstructs a missing account/group from another account's same-ID conversation. */
    fun isCurrent(
        context: Context,
        target: NotificationTarget,
        signedInAccounts: Set<String>,
        locked: Boolean,
    ): Boolean {
        val capability = target.shortcutCapability ?: return true
        return !locked &&
            target.accountRef in signedInAccounts &&
            capability.accountRef == target.accountRef &&
            capability.groupIdHex == target.groupIdHex &&
            PinnedConversationTokens.create(context).isValid(capability)
    }

    /** Android's launcher is the sole owner of the destination mapping; no routing table is persisted in the app. */
    private fun uri(
        context: Context,
        capability: PinnedConversationCapability,
    ): Uri =
        Uri
            .Builder()
            .scheme(SCHEME)
            .authority("conversation")
            .appendPath(checkNotNull(capability.keyedShortcutIdOrNull(context)))
            .appendQueryParameter("account", capability.accountRef)
            .appendQueryParameter("group", capability.groupIdHex)
            .appendQueryParameter("account_token", capability.accountToken)
            .appendQueryParameter("group_token", capability.groupToken)
            .build()
}
