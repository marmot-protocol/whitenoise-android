package dev.ipf.whitenoise.android.widget

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.annotation.WorkerThread
import dev.ipf.whitenoise.android.state.KeystoreSecureStore
import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
import dev.ipf.whitenoise.android.state.SecureStoreKeyProviderHolder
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

/** Durable launcher/UI configuration for conversation widgets; every Keystore access runs on IO. */
internal class ConversationWidgetConfiguration(
    private val context: Context,
) {
    private val store by lazy {
        if (legacyCleared.compareAndSet(false, true)) {
            val legacy =
                context.applicationContext.getSharedPreferences("conversation_widget_choices", Context.MODE_PRIVATE)
            if (legacy.all.isNotEmpty()) legacy.edit().clear().apply()
        }
        KeystoreSecureStore(context, STORE_NAME, keyProviders.current)
    }

    fun currentMutationVersion(): Long = mutationVersion.get()

    suspend fun read(id: Int): ConversationWidgetChoice? = offMain { storedChoice(id) }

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

    suspend fun remove(id: Int) {
        offMain { withMutationSeqlock { store.write(id.toString(), null) } }
    }

    suspend fun forget(
        id: Int,
        choice: ConversationWidgetChoice,
    ) {
        offMain { if (storedChoice(id) == choice) withMutationSeqlock { store.write(id.toString(), null) } }
    }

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

    private inline fun <T> withMutationSeqlock(block: () -> T): T {
        mutationVersion.incrementAndGet()
        return try {
            block()
        } finally {
            mutationVersion.incrementAndGet()
        }
    }

    @WorkerThread
    private fun storedChoice(id: Int): ConversationWidgetChoice? =
        runCatching {
            val choice = store.readAll()[id.toString()]?.let(::JSONObject) ?: return@runCatching null
            val account = choice.getString("account").takeIf(String::isNotBlank) ?: return@runCatching null
            ConversationWidgetChoice(
                account,
                choice.optBoolean("all", false),
                false,
                choice.optBoolean("unread", false),
            )
        }.getOrNull()

    private suspend fun <T> offMain(op: () -> T): T = withContext(Dispatchers.IO) { synchronized(mutationLock, op) }

    companion object {
        private val mutationLock = Any()
        private val legacyCleared = AtomicBoolean(false)
        private val mutationVersion = AtomicLong(0L)
        private const val STORE_NAME = "conversation_widget_choices.keystore"
        private const val KEY_ALIAS = "whitenoise_conversation_widget_choices"
        private val keyProviders = SecureStoreKeyProviderHolder(KEY_ALIAS)

        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) = keyProviders.install(provider)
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
): List<ConversationWidgetRow> =
    if (!unlocked || choice.account !in accounts) {
        emptyList()
    } else {
        rows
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
