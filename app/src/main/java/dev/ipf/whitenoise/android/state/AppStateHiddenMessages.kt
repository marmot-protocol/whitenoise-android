package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val hiddenMessagesStoreLock = Any()
private var hiddenMessagesStoreHolder: Triple<Context, SharedPreferences, MessageHideSecureStore>? = null

internal val WhiteNoiseAppState.hiddenMessagesStore: MessageHideSecureStore
    get() =
        synchronized(hiddenMessagesStoreLock) {
            hiddenMessagesStoreHolder
                ?.takeIf { it.first === appContext && it.second === preferences }
                ?.third
                ?: run {
                    val mainPrefs = appContext.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
                    val store =
                        if (preferences === mainPrefs) {
                            MessageHideSecureStore.create(appContext, preferences)
                        } else {
                            MessageHideSecureStore.forPreferences(preferences)
                        }
                    hiddenMessagesStoreHolder = Triple(appContext, preferences, store)
                    store
                }
        }

/**
 * Returns the locally hidden message IDs for [accountRef] and [groupIdHex], or `null` when the encrypted
 * hidden-message store cannot currently be read (for example while the Keystore is unavailable at cold start).
 *
 * There is deliberately no variant that reads `null` as "nothing hidden" (#5909). Every caller must withhold what
 * it would show until the store opens. A `null` answer starts the reread that publishes the real list once it does,
 * and any later read that opens the store publishes it at once (see [scheduleHiddenMessageStoreRecovery] and
 * [noteHiddenMessageStoreReadable]).
 */
internal fun WhiteNoiseAppState.hiddenMessageIdsInGroupOrNull(
    accountRef: String?,
    groupIdHex: String,
): Set<String>? {
    val key = MessageHidePreferences.preferenceKey(accountRef, groupIdHex) ?: return emptySet()
    val cached = hiddenMessageIdsByAccountGroup[key]?.value
    val ids = cached ?: hiddenMessagesStore.readHiddenIdsOrNull(key)
    when {
        ids == null -> scheduleHiddenMessageStoreRecovery(key)
        cached == null -> noteHiddenMessageStoreReadable(key)
    }
    if (ids != null) scheduleChatUpgradeDiscoveryRetryIfPending(accountRef)
    return ids
}

/**
 * Hides one message on this device only, persisting it encrypted for its account and conversation, and retracts
 * any notification content that carried it (#3323). Returns whether the hide was stored.
 */
suspend fun WhiteNoiseAppState.hideMessageForMe(
    accountRef: String?,
    groupIdHex: String,
    messageIdHex: String,
): Boolean {
    val hidden =
        hiddenMessageMutationMutex.withLock {
            val key = MessageHidePreferences.preferenceKey(accountRef, groupIdHex) ?: return@withLock false
            val updated =
                withContext(Dispatchers.IO) {
                    MessageHidePreferences.hideMessage(hiddenMessagesStore, accountRef, groupIdHex, messageIdHex)
                }
                    ?: return@withLock false
            val state = hiddenMessageIdsByAccountGroup.getOrPut(key) { mutableStateOf(updated) }
            state.value = updated
            true
        }
    // A successful local hide retracts the message's notification content too (#3323).
    if (hidden && accountRef != null) {
        scheduleChatUpgradeDiscoveryRetryIfPending(accountRef)
        // The hide is already persisted, so its retraction completes even if the caller is cancelled.
        withContext(NonCancellable) {
            retractNotificationContent(RemovedNotificationMessage(accountRef, groupIdHex, messageIdHex))
        }
    }
    return hidden
}

suspend fun WhiteNoiseAppState.clearHiddenMessagesForAccount(accountRef: String): Boolean =
    withContext(NonCancellable) {
        hiddenMessageMutationMutex.withLock {
            val prefix = MessageHidePreferences.accountKeyPrefix(accountRef) ?: return@withLock false
            val cleared =
                withContext(Dispatchers.IO) {
                    MessageHidePreferences.clearAccount(hiddenMessagesStore, accountRef)
                }
            if (!cleared) return@withLock false
            hiddenMessageIdsByAccountGroup.removeAll { it.startsWith(prefix) }
            true
        }
    }

/**
 * Account residue reconciliation hook: durably removes hidden-message sets belonging to every account matched by
 * [match], throwing on commit failure so reconciliation retries on the next account list.
 */
internal fun WhiteNoiseAppState.removeHiddenMessagesForAccounts(match: AccountResidueMatch) {
    val predicate: (String) -> Boolean = { key ->
        lengthPrefixedAccount(key, MessageHidePreferences.KEY_PREFIX)?.let(match::trimmedLabel) == true
    }
    hiddenMessagesStore.removeMatchingDurably(throwOnCommitFailure = true, predicate = predicate)
    hiddenMessageIdsByAccountGroup.removeAll(predicate)
}

/** Moves local hidden-message IDs across an MLS group upgrade as a union, retrying if Keystore is unavailable. */
internal suspend fun WhiteNoiseAppState.moveHiddenMessagesForGroup(
    accountRef: String,
    previousId: String,
    currentId: String,
) {
    val oldKey = MessageHidePreferences.preferenceKey(accountRef, previousId)
    val newKey = MessageHidePreferences.preferenceKey(accountRef, currentId)
    if (oldKey == null || newKey == null || oldKey == newKey) return
    val moved =
        withContext(NonCancellable) {
            hiddenMessageMutationMutex.withLock {
                val merged =
                    withContext(Dispatchers.IO) {
                        hiddenMessagesStore.moveGroup(oldKey, newKey)
                    }
                if (merged != null) {
                    hiddenMessageIdsByAccountGroup.remove(oldKey)
                    hiddenMessageIdsByAccountGroup.getOrPut(newKey) { mutableStateOf(merged) }.value = merged
                    true
                } else {
                    false
                }
            }
        }
    val hasMountedSuccessor =
        moved &&
            conversationControllers.snapshot().any {
                it.conversationAccountRef == accountRef && it.group.groupIdHex.equals(currentId, true)
            }
    if (hasMountedSuccessor) {
        withContext(Dispatchers.Main.immediate) {
            conversationControllers
                .snapshot()
                .filter { it.conversationAccountRef == accountRef && it.group.groupIdHex.equals(currentId, true) }
                .forEach { it.publishTimelineFromIndexes() }
        }
    }
}

private fun WhiteNoiseAppState.scheduleChatUpgradeDiscoveryRetryIfPending(accountRef: String?) {
    val owner = chatUpgradeOwner(accountRef) ?: return
    if (!chatMuteOwner.upgrades.needsDiscoveryRetry(owner.label, owner)) return
    boundChats(owner.label)?.upgrades?.retryDiscoveryIfNeeded()
}
