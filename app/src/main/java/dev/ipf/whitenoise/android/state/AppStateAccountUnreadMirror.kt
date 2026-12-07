package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.AccountAttentionStateFfi

/**
 * The confirmed unread value MDK's live attention summary holds for [accountIdHex], or null while that account has no
 * Ready total. A Ready total already counts every chat and manual reminder, so it is exactly what the legacy
 * chat-list and roster fold would approximate and callers can skip that scan.
 */
internal fun WhiteNoiseAppState.readyMirrorUnreadValue(accountIdHex: String): AccountUnreadValue? {
    val snapshot = runtimeMirrors.attention.latest ?: return null
    val ready =
        snapshot.accounts.firstOrNull { it.accountIdHex == accountIdHex }?.state as? AccountAttentionStateFfi.Ready
            ?: return null
    return AccountUnreadValue(ready.total.badgeCount(), AccountUnreadFreshness.CONFIRMED, false)
}
