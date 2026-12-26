package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.marmotkit.MarmotInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal interface ChatMuteGateway {
    fun read(
        accountRef: String,
        groupIdHex: String,
    ): ChatNotificationSettingsFfi

    fun mute(
        accountRef: String,
        groupIdHex: String,
        mutedUntilMs: Long?,
    ): ChatNotificationSettingsFfi

    fun unmute(
        accountRef: String,
        groupIdHex: String,
    ): ChatNotificationSettingsFfi

    /** Sets which messages in one chat notify (mdk#4318), leaving the mute unchanged. */
    fun setMode(
        accountRef: String,
        groupIdHex: String,
        mode: ChatNotificationModeFfi,
    ): ChatNotificationSettingsFfi
}

internal class MarmotChatMuteGateway(
    private val marmot: () -> MarmotInterface,
) : ChatMuteGateway {
    override fun read(
        accountRef: String,
        groupIdHex: String,
    ): ChatNotificationSettingsFfi = marmot().chatNotificationSettings(accountRef, groupIdHex)

    override fun mute(
        accountRef: String,
        groupIdHex: String,
        mutedUntilMs: Long?,
    ): ChatNotificationSettingsFfi = marmot().setChatMuted(accountRef, groupIdHex, mutedUntilMs)

    override fun unmute(
        accountRef: String,
        groupIdHex: String,
    ): ChatNotificationSettingsFfi = marmot().clearChatMuted(accountRef, groupIdHex)

    /** Writes the chat's notification mode to MDK. */
    override fun setMode(
        accountRef: String,
        groupIdHex: String,
        mode: ChatNotificationModeFfi,
    ): ChatNotificationSettingsFfi = marmot().setChatNotificationMode(accountRef, groupIdHex, mode)
}

/** Serialized, off-main command boundary for MDK-owned chat mute state. */
internal class ChatMuteRepository(
    private val gateway: ChatMuteGateway,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val lockTableGuard = Any()
    private val lockTable = mutableMapOf<Key, Entry>()
    private val commandQueueGuard = Any()
    private val commandTails = mutableMapOf<Key, CompletableDeferred<Unit>>()

    /** Each chat's multi-step notification changes, so one runs from its first read to its last write alone. */
    private val transitions = KeyedMutexPool()
    private val _modeWrites = MutableStateFlow<Map<Pair<String, String>, ChatNotificationModeFfi>>(emptyMap())

    /**
     * The last mode MDK confirmed for each chat written in this process, keyed by account and group. A change
     * makes screens read MDK again, and the value stands in when that read fails.
     */
    val modeWrites: StateFlow<Map<Pair<String, String>, ChatNotificationModeFfi>> = _modeWrites.asStateFlow()

    suspend fun settings(
        accountRef: String,
        groupIdHex: String,
    ): Result<ChatNotificationSettingsFfi> = call(accountRef, groupIdHex) { gateway.read(accountRef, groupIdHex) }

    suspend fun setMuted(
        accountRef: String,
        groupIdHex: String,
        mutedUntilMs: Long?,
        isCurrent: () -> Boolean = { true },
    ): Result<ChatNotificationSettingsFfi> =
        command(accountRef, groupIdHex) {
            if (!isCurrent()) throw CancellationException("Chat action owner retired")
            resolveAmbiguous(
                accountRef = accountRef,
                groupIdHex = groupIdHex,
                matches = { it.muted && it.mutedUntilMs == mutedUntilMs },
            ) { gateway.mute(accountRef, groupIdHex, mutedUntilMs) }
        }

    suspend fun clearMuted(
        accountRef: String,
        groupIdHex: String,
        isCurrent: () -> Boolean = { true },
    ): Result<ChatNotificationSettingsFfi> =
        command(accountRef, groupIdHex) {
            if (!isCurrent()) throw CancellationException("Chat action owner retired")
            resolveAmbiguous(
                accountRef = accountRef,
                groupIdHex = groupIdHex,
                matches = { !it.muted },
            ) { gateway.unmute(accountRef, groupIdHex) }
        }

    /**
     * Runs [block] as the chat's only multi-step notification change, after every earlier one has finished, in the
     * order the calls arrived. Single commands keep their own queue, so [block] may still call them.
     */
    suspend fun <T> transition(
        accountRef: String,
        groupIdHex: String,
        block: suspend () -> T,
    ): T = transitions.withLock(ChatMutePreferences.compositeKey(accountRef, groupIdHex), block)

    /**
     * Writes [mode] to MDK, an ambiguous failure succeeds only when MDK already reports [mode]. A write that
     * [isCurrent] no longer allows when its turn comes fails without reaching MDK.
     */
    suspend fun setMode(
        accountRef: String,
        groupIdHex: String,
        mode: ChatNotificationModeFfi,
        isCurrent: () -> Boolean = { true },
    ): Result<ChatNotificationSettingsFfi> =
        command(accountRef, groupIdHex) {
            check(isCurrent()) { "Chat notification write retired" }
            resolveAmbiguous(
                accountRef = accountRef,
                groupIdHex = groupIdHex,
                matches = { it.mode == mode },
            ) { gateway.setMode(accountRef, groupIdHex, mode) }
        }.onSuccess { confirmed -> _modeWrites.update { it + ((accountRef to groupIdHex) to confirmed.mode) } }

    private suspend fun command(
        accountRef: String,
        groupIdHex: String,
        block: () -> ChatNotificationSettingsFfi,
    ): Result<ChatNotificationSettingsFfi> {
        val key = Key(accountRef, groupIdHex)
        val completion = CompletableDeferred<Unit>()
        val predecessor =
            synchronized(commandQueueGuard) {
                commandTails.put(key, completion)
            }
        try {
            predecessor?.await()
            return call(accountRef, groupIdHex, block = block)
        } finally {
            completion.complete(Unit)
            synchronized(commandQueueGuard) {
                if (commandTails[key] === completion) commandTails.remove(key)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun resolveAmbiguous(
        accountRef: String,
        groupIdHex: String,
        matches: (ChatNotificationSettingsFfi) -> Boolean,
        command: () -> ChatNotificationSettingsFfi,
    ): ChatNotificationSettingsFfi =
        try {
            command()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cause: Exception) {
            val authoritative = runCatching { gateway.read(accountRef, groupIdHex) }.getOrNull()
            if (authoritative != null && matches(authoritative)) authoritative else throw cause
        }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun call(
        accountRef: String,
        groupIdHex: String,
        block: () -> ChatNotificationSettingsFfi,
    ): Result<ChatNotificationSettingsFfi> =
        withContext(ioDispatcher) {
            val key = Key(accountRef, groupIdHex)
            val entry = synchronized(lockTableGuard) { lockTable.getOrPut(key) { Entry() }.also { it.users++ } }
            try {
                entry.mutex.withLock {
                    try {
                        Result.success(block())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (cause: Exception) {
                        Result.failure(cause)
                    }
                }
            } finally {
                synchronized(lockTableGuard) {
                    entry.users--
                    if (entry.users == 0 && lockTable[key] === entry) lockTable.remove(key)
                }
            }
        }

    private data class Key(
        val accountRef: String,
        val groupIdHex: String,
    )

    private class Entry(
        val mutex: Mutex = Mutex(),
        var users: Int = 0,
    )
}
