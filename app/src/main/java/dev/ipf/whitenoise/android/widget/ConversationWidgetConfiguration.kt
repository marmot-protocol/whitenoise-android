package dev.ipf.whitenoise.android.widget

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import dev.ipf.whitenoise.android.state.AndroidKeystoreSecretKeyProvider
import dev.ipf.whitenoise.android.state.KeystoreSecureStore
import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal data class ConversationWidgetChoice(
    val account: String,
    val allAccounts: Boolean = false,
    val previews: Boolean = false,
    val unreadOnly: Boolean = false,
)

/**
 * Only launcher/UI configuration is durable. Rows are rebuilt from current native projections. Every read and write
 * opens the encrypted map through the Keystore, so each one runs on IO and building a configuration does no disk work.
 */
internal class ConversationWidgetConfiguration(
    private val context: Context,
) {
    private val store by lazy {
        // This unreleased configuration had no encrypted migration source. Reconfigure safely
        // rather than retain account selectors or revive a legacy preview preference in plaintext.
        if (legacyCleared.compareAndSet(false, true)) {
            val legacy =
                context.applicationContext.getSharedPreferences(
                    "conversation_widget_choices",
                    Context.MODE_PRIVATE,
                )
            if (legacy.all.isNotEmpty()) legacy.edit().clear().apply()
        }
        KeystoreSecureStore(context, STORE_NAME, keyProvider)
    }

    /** Monotonic process-wide mutation counter so one refresh skips 2nd/3rd Keystore re-reads when unchanged. */
    fun currentMutationVersion(): Long = mutationVersion.get()

    /** Widget [id]'s saved choice, or null when it has none or the store cannot be opened. */
    suspend fun read(id: Int): ConversationWidgetChoice? = offMain { storedChoice(id) }

    /** Durably saves [choice] for widget [id], returning whether the write landed. */
    suspend fun save(
        id: Int,
        choice: ConversationWidgetChoice,
    ): Boolean {
        require(id > 0 && choice.account.isNotBlank())
        val value =
            JSONObject()
                .put("account", choice.account)
                .put("all", choice.allAccounts)
                .put("unread", choice.unreadOnly)
                .toString()
        return offMain { withMutationSeqlock { store.putAllDurably(mapOf(id.toString() to value)) } }
    }

    /** Forgets widget [id]'s choice. */
    suspend fun remove(id: Int) {
        offMain { withMutationSeqlock { store.write(id.toString(), null) } }
    }

    /** Forgets widget [id]'s choice only while it is still [choice], so a newer saved choice survives. */
    suspend fun forget(
        id: Int,
        choice: ConversationWidgetChoice,
    ) {
        offMain {
            if (storedChoice(id) == choice) {
                withMutationSeqlock { store.write(id.toString(), null) }
            }
        }
    }

    /**
     * Forgets each widget choice whose account label [removeAccount] accepts, and that widget asks to be set up again.
     * Blocking, because account cleanup calls it from inside its own IO work.
     */
    @WorkerThread
    fun removeAccounts(removeAccount: (String) -> Boolean) {
        synchronized(mutationLock) {
            val current = store.readAll()
            val kept =
                current.filterValues { value ->
                    !runCatching { removeAccount(JSONObject(value).getString("account")) }.getOrDefault(false)
                }
            if (kept.size != current.size) {
                withMutationSeqlock { check(store.replaceAllDurably(kept)) { "widget cleanup not saved" } }
            }
        }
    }

    /** Seqlock guard: odd version while a write is in flight, even once settled. */
    private inline fun <T> withMutationSeqlock(block: () -> T): T {
        mutationVersion.incrementAndGet()
        return try {
            block()
        } finally {
            mutationVersion.incrementAndGet()
        }
    }

    /** Parses widget [id]'s saved choice. Callers hold [mutationLock] on IO through [offMain]. */
    @WorkerThread
    private fun storedChoice(id: Int): ConversationWidgetChoice? =
        runCatching {
            val choice = store.readAll()[id.toString()]?.let(::JSONObject) ?: return@runCatching null
            val account = choice.getString("account").takeIf { it.isNotBlank() } ?: return@runCatching null
            ConversationWidgetChoice(
                account,
                choice.optBoolean("all", false),
                false,
                choice.optBoolean("unread", false),
            )
        }.getOrNull()

    /** Runs one store access on IO under the shared lock, so no caller waits on the Keystore from the main thread. */
    private suspend fun <T> offMain(op: () -> T): T = withContext(Dispatchers.IO) { synchronized(mutationLock, op) }

    companion object {
        // Each configuration instance wraps its own store; all updates share one encrypted map.
        private val mutationLock = Any()
        private val legacyCleared = AtomicBoolean(false)
        private val mutationVersion = AtomicLong(0L)
        private const val STORE_NAME = "conversation_widget_choices.keystore"
        private const val KEY_ALIAS = "whitenoise_conversation_widget_choices"
        private var keyProvider: SecureStoreKeyProvider = AndroidKeystoreSecretKeyProvider(KEY_ALIAS)

        /** Robolectric cannot load Android Keystore; production always uses its existing key. */
        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) {
            keyProvider = provider ?: AndroidKeystoreSecretKeyProvider(KEY_ALIAS)
        }
    }
}

internal data class ConversationWidgetRow(
    val account: String,
    val group: String,
    val title: String,
    val unread: Boolean,
    val preview: String? = null,
    val activity: ULong = 0uL,
    val accountDisplayTitle: String? = null,
)

internal fun selectConversationWidgetRows(
    choice: ConversationWidgetChoice,
    accounts: Set<String>,
    unlocked: Boolean,
    rows: List<ConversationWidgetRow>,
    limit: Int,
): List<ConversationWidgetRow> {
    if (!unlocked || choice.account !in accounts) return emptyList()
    return rows
        .asSequence()
        .filter { it.account in accounts && (choice.allAccounts || it.account == choice.account) }
        .filter { !choice.unreadOnly || it.unread }
        .distinctBy { it.account to it.group }
        .sortedByDescending { it.activity }
        .take(limit.coerceIn(1, MAX_WIDGET_ROWS))
        .map { it.copy(preview = null) }
        .toList()
}

internal const val MAX_WIDGET_ROWS = 8
