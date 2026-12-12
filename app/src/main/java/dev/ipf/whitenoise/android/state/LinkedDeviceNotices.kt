package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit

/**
 * Remembers which linked-device notices the user put away: the chat list's "Missing older chats?" notice, once per
 * account and linked device slot, so linking this device again brings it back, and a chat's "Ready for linked
 * devices" banner, for [READY_BANNER_COOLDOWN_MS] per account and chat, so an admin who has not turned it on is
 * reminded later. It is presentation state only, and MDK's answers decide whether either notice applies at all.
 */
@Stable
internal class LinkedDeviceNotices(
    private val preferences: SharedPreferences,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val mutationLock = Any()

    // Bumped on every write so composables that read a dismissal are redrawn.
    private var revision by mutableIntStateOf(0)

    /**
     * Advances whenever this device allows linked devices in a chat, so a closed-chat count read elsewhere, which MDK
     * announces no event for, is read again.
     */
    var chatsOpened by mutableIntStateOf(0)
        private set

    /** Records that linked devices were allowed in at least one chat. */
    fun chatsOpened() {
        chatsOpened++
    }

    /** Whether the post-link notice was dismissed for [account] while this device held [slotIdHex]. */
    fun postLinkNoticeDismissed(
        account: String,
        slotIdHex: String,
    ): Boolean {
        revision
        return preferences.getBoolean(postLinkKey(account, slotIdHex), false)
    }

    /** Puts the post-link notice away for good for [account] and this device's [slotIdHex]. */
    fun dismissPostLinkNotice(
        account: String,
        slotIdHex: String,
    ) {
        preferences.edit { putBoolean(postLinkKey(account, slotIdHex), true) }
        revision++
    }

    /** Whether the ready banner for [groupIdHex] was dismissed for [account] less than the cooldown ago. */
    fun readyBannerCoolingDown(
        account: String,
        groupIdHex: String,
    ): Boolean {
        revision
        val until = preferences.getLong(readyKey(account, groupIdHex), 0L)
        return nowMs() < until
    }

    /** Hides the ready banner for [groupIdHex] for [READY_BANNER_COOLDOWN_MS]; Chat details keeps the action. */
    fun dismissReadyBanner(
        account: String,
        groupIdHex: String,
    ) {
        preferences.edit { putLong(readyKey(account, groupIdHex), nowMs() + READY_BANNER_COOLDOWN_MS) }
        revision++
    }

    /** Forgets every dismissal kept for [account], committed synchronously when the account leaves this device. */
    fun forgetAccount(account: String) {
        val target = account.lowercase()
        removeMatchingAccounts(throwOnCommitFailure = false) { it == target }
    }

    /** Durably forgets dismissals for every account [removeAccount] selects. */
    fun removeAccounts(removeAccount: (String) -> Boolean) {
        removeMatchingAccounts(throwOnCommitFailure = true, removeAccount = removeAccount)
    }

    private fun removeMatchingAccounts(
        throwOnCommitFailure: Boolean,
        removeAccount: (String) -> Boolean,
    ) {
        synchronized(mutationLock) {
            val keys =
                preferences.all.keys.filter { key ->
                    val body =
                        when {
                            key.startsWith(POST_LINK_PREFIX) -> key.removePrefix(POST_LINK_PREFIX)
                            key.startsWith(READY_PREFIX) -> key.removePrefix(READY_PREFIX)
                            else -> null
                        }
                    val account = body?.substringBeforeLast(SEPARATOR, "")?.takeIf(String::isNotEmpty)
                    account != null && removeAccount(account)
                }
            if (keys.isEmpty()) return
            val editor = preferences.edit()
            keys.forEach(editor::remove)
            val saved = editor.commit()
            if (!saved) {
                check(!throwOnCommitFailure) { "linked device notice cleanup not saved" }
                return
            }
            revision++
        }
    }

    /** The preference holding the post-link dismissal for [account] and [slotIdHex]. */
    private fun postLinkKey(
        account: String,
        slotIdHex: String,
    ) = POST_LINK_PREFIX + account.lowercase() + SEPARATOR + slotIdHex.lowercase()

    /** The preference holding the time the ready banner for [account] and [groupIdHex] may return. */
    private fun readyKey(
        account: String,
        groupIdHex: String,
    ) = READY_PREFIX + account.lowercase() + SEPARATOR + groupIdHex.lowercase()

    internal companion object {
        const val PREFERENCES_NAME = "whitenoise.linked_device_notices"

        /** How long a dismissed "Ready for linked devices" banner stays away: three days, as on iOS. */
        const val READY_BANNER_COOLDOWN_MS = 3L * 24 * 60 * 60 * 1000
        private const val POST_LINK_PREFIX = "post_link."
        private const val READY_PREFIX = "ready_until."
        private const val SEPARATOR = ":"

        @Volatile
        private var shared: Pair<Context, LinkedDeviceNotices>? = null

        /** The one store for the process, so the chat list, the chat and Settings see the same dismissals. */
        fun shared(context: Context): LinkedDeviceNotices {
            val app = context.applicationContext
            shared?.takeIf { it.first === app }?.second?.let { return it }
            return synchronized(this) {
                shared?.takeIf { it.first === app }?.second
                    ?: LinkedDeviceNotices(
                        app.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
                    ).also { shared = app to it }
            }
        }
    }
}

/** Forgets a wiped [account]'s link requests, linked-device notices, and offer/repair state. */
internal fun WhiteNoiseAppState.forgetDeviceLinkState(
    account: String,
    accountIdHex: String? = null,
) {
    deviceLinkRequests.forgetAccount(account)
    LinkedDeviceNotices.shared(appContext).forgetAccount(account)
    accountIdHex?.let { DeviceLinkOffers.shared(appContext).forgetAccount(it) }
}
