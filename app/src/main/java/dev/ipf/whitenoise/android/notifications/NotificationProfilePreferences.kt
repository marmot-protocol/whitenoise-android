package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.ChatUpgradeUnsavedException
import dev.ipf.whitenoise.android.state.KeystoreSecureStore
import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
import dev.ipf.whitenoise.android.state.SecureStoreKeyProviderHolder
import dev.ipf.whitenoise.android.state.persistAndRetireLegacyKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.transformLatest
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.time.ZoneId
import java.util.Locale

private const val DISPLAY_TRANSITION_MAX_WAIT_MS = 60_000L

/**
 * Device-local notification profiles (#3601), persisted encrypted at rest via [KeystoreSecureStore] with
 * one-way migration from legacy plaintext preferences. Every write commits durably before publishing.
 */
@Suppress("TooManyFunctions")
internal class NotificationProfilePreferences(
    context: Context,
    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
    private val clock: () -> Long = System::currentTimeMillis,
    displayScope: CoroutineScope = CoroutineScope(Dispatchers.Default),
) {
    private val appContext = context.applicationContext
    private val secureStore: KeystoreSecureStore = createSecureStore(appContext, preferences)
    private val mutationLock = Any()
    private var loadFailed = false
    private val _state = MutableStateFlow(load(appContext))
    val state: StateFlow<NotificationProfilesState> = _state.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeForDisplay by lazy {
        state
            .transformLatest { profileState ->
                while (true) {
                    val nowMs = clock()
                    val zone = ZoneId.systemDefault()
                    emit(activeNotificationProfile(profileState, nowMs, zone))
                    val timedManual =
                        when (val manual = profileState.manual) {
                            is NotificationProfileManual.On -> manual.untilMs != null
                            is NotificationProfileManual.Paused -> true
                            null -> false
                        }
                    if (!timedManual && profileState.profiles.none { it.schedule?.enabled == true }) break
                    val next = nextNotificationProfileTransitionMs(profileState, nowMs, zone)
                    val waitMs =
                        next?.let { (it - nowMs).coerceIn(1L, DISPLAY_TRANSITION_MAX_WAIT_MS) }
                            ?: DISPLAY_TRANSITION_MAX_WAIT_MS
                    delay(waitMs)
                }
            }.distinctUntilChanged()
            .shareIn(displayScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)
    }

    fun active(
        nowMs: Long = clock(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): ActiveNotificationProfile? = activeNotificationProfile(_state.value, nowMs, zone)

    fun save(
        profile: NotificationProfile,
        nowMs: Long = clock(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean =
        mutate { current ->
            val name = normalizedNotificationProfileName(profile.name)
            val schedule = profile.schedule
            val isNew = current.profiles.none { it.id == profile.id }
            val invalid =
                name.isEmpty() ||
                    (schedule?.enabled == true && !schedule.isValid) ||
                    (isNew && current.profiles.size >= MAX_NOTIFICATION_PROFILES)
            if (invalid) return@mutate null
            val saved =
                profile.copy(
                    name = name,
                    allowedChats = profile.allowedChats.map(::normalizedChat).toSet(),
                    allowedPeople = profile.allowedPeople.map(::normalizedPerson).toSet(),
                    emoji = normalizedNotificationProfileEmoji(profile.emoji),
                )
            val profiles =
                if (isNew) current.profiles + saved else current.profiles.map { if (it.id == saved.id) saved else it }
            val previous = current.profiles.firstOrNull { it.id == saved.id }?.schedule
            val endsPause =
                current.manual is NotificationProfileManual.Paused &&
                    previous != saved.schedule &&
                    listOfNotNull(previous, saved.schedule).any { scheduleWindowContaining(it, nowMs, zone) != null }
            current.copy(profiles = profiles, manual = if (endsPause) null else current.manual)
        }

    fun delete(profileId: String): Boolean =
        mutate { current ->
            if (current.profiles.none { it.id == profileId }) return@mutate null
            val manual = current.manual.takeUnless { it is NotificationProfileManual.On && it.profileId == profileId }
            current.copy(profiles = current.profiles.filterNot { it.id == profileId }, manual = manual)
        }

    fun turnOn(
        profileId: String,
        untilMs: Long?,
        nowMs: Long = clock(),
    ): Boolean =
        mutate { current ->
            val valid = current.profiles.any { it.id == profileId } && (untilMs == null || untilMs > nowMs)
            if (!valid) return@mutate null
            current.copy(manual = NotificationProfileManual.On(profileId, untilMs))
        }

    fun turnOff(
        nowMs: Long = clock(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean =
        mutate { current ->
            val openUntil =
                current.profiles
                    .mapNotNull { profile -> profile.schedule?.let { scheduleWindowContaining(it, nowMs, zone) } }
                    .maxOfOrNull { it.endMs }
            current.copy(manual = openUntil?.let { NotificationProfileManual.Paused(it, nowMs) })
        }

    fun setShowInChatList(show: Boolean): Boolean = mutate { it.copy(showInChatList = show) }

    fun setTileAdded(added: Boolean): Boolean = mutate { it.copy(tileAdded = added) }

    fun retainAccounts(accountRefs: Collection<String>) {
        val retained = accountRefs.toSet()
        removeMatchingAccounts(throwOnCommitFailure = false) { it !in retained }
    }

    fun removeAccounts(match: AccountResidueMatch) {
        removeMatchingAccounts(throwOnCommitFailure = true) { match.label(it) }
    }

    /** Moves any allowed-chat entry from [previousId] to [currentId] across an MLS group upgrade. */
    fun moveAllowedChat(
        account: String,
        previousId: String,
        currentId: String,
    ) {
        val oldChat = normalizedChat(NotificationProfileChat(account, previousId))
        val newChat = normalizedChat(NotificationProfileChat(account, currentId))
        if (oldChat.groupIdHex.isEmpty() || newChat.groupIdHex.isEmpty() || oldChat == newChat) return
        synchronized(mutationLock) {
            if (!ensureLoadedLocked()) {
                throw ChatUpgradeUnsavedException(message = "notification profiles unavailable for chat upgrade")
            }
            val current = _state.value
            val updated =
                current.copy(
                    profiles =
                        current.profiles.map { profile ->
                            if (oldChat in profile.allowedChats) {
                                profile.copy(allowedChats = (profile.allowedChats - oldChat) + newChat)
                            } else {
                                profile
                            }
                        },
                )
            if (updated == current) return
            if (!persistDurablyLocked(updated)) {
                throw ChatUpgradeUnsavedException(message = "notification profile chat move not saved")
            }
            if (preferences.contains(STATE_KEY)) preferences.edit().remove(STATE_KEY).commit()
            _state.value = updated
        }
    }

    /** Returns normalized group IDs referenced by any profile's allowed-chats list for [account]. */
    fun allowedChatGroupIdsForAccount(
        account: String,
        onSnapshot: (NotificationProfilesState) -> Unit = {},
    ): Set<String> =
        synchronized(mutationLock) {
            check(ensureLoadedLocked()) { "notification profiles unavailable" }
            val snapshot = _state.value
            onSnapshot(snapshot)
            snapshot.profiles.flatMapTo(mutableSetOf()) { profile ->
                profile.allowedChats
                    .filter { it.accountRef == account }
                    .map { it.groupIdHex }
            }
        }

    @Suppress("ReturnCount")
    private fun removeMatchingAccounts(
        throwOnCommitFailure: Boolean,
        removeAccount: (String) -> Boolean,
    ) {
        synchronized(mutationLock) {
            if (!ensureLoadedLocked()) {
                check(!throwOnCommitFailure) { "notification profile cleanup not saved" }
                return
            }
            val current = _state.value
            val updated =
                current.copy(
                    profiles =
                        current.profiles.map { profile ->
                            profile.copy(
                                allowedChats =
                                    profile.allowedChats.filterTo(HashSet()) { !removeAccount(it.accountRef) },
                                allowedPeople =
                                    profile.allowedPeople.filterTo(HashSet()) { !removeAccount(it.accountRef) },
                            )
                        },
                )
            if (updated == current && !preferences.contains(STATE_KEY)) return
            val saved =
                preferences.persistAndRetireLegacyKey(
                    legacyKey = STATE_KEY,
                    errorMessage = if (throwOnCommitFailure) "notification profile cleanup not saved" else null,
                    legacyErrorMessage =
                        if (throwOnCommitFailure) "legacy notification profile cleanup not saved" else null,
                ) { persistDurablyLocked(updated) }
            if (saved) _state.value = updated
        }
    }

    private fun ensureLoadedLocked(): Boolean =
        if (!loadFailed) {
            true
        } else {
            val reloaded = load(appContext)
            if (!loadFailed) _state.value = reloaded
            !loadFailed
        }

    private fun mutate(change: (NotificationProfilesState) -> NotificationProfilesState?): Boolean =
        synchronized(mutationLock) {
            if (!ensureLoadedLocked()) return@synchronized false
            val updated = change(_state.value)?.withoutExpiredManual(clock()) ?: return@synchronized false
            persistDurablyLocked(updated).also { committed ->
                if (committed) {
                    if (preferences.contains(STATE_KEY)) preferences.edit().remove(STATE_KEY).commit()
                    _state.value = updated
                }
            }
        }

    private fun persistDurablyLocked(state: NotificationProfilesState): Boolean =
        try {
            secureStore.replaceAllDurably(mapOf(STATE_KEY to encodeProfiles(state).toString()))
        } catch (_: GeneralSecurityException) {
            false
        }

    @Suppress("ReturnCount")
    private fun load(context: Context): NotificationProfilesState {
        val encrypted =
            try {
                secureStore.readAll(fresh = true)
            } catch (_: GeneralSecurityException) {
                loadFailed = true
                return NotificationProfilesState()
            }
        loadFailed = false
        val sealedRaw = encrypted[STATE_KEY]
        if (sealedRaw != null) {
            if (preferences.contains(STATE_KEY)) runCatching { preferences.edit().remove(STATE_KEY).commit() }
            return runCatching { decodeProfiles(JSONObject(sealedRaw)) }.getOrNull() ?: NotificationProfilesState()
        }
        val legacyStored = runCatching { preferences.getString(STATE_KEY, null) }
        val legacyRaw = legacyStored.getOrNull()
        return when {
            legacyRaw != null -> {
                val decoded =
                    runCatching { decodeProfiles(JSONObject(legacyRaw)) }.getOrNull()
                        ?: return NotificationProfilesState()
                val migrated =
                    try {
                        secureStore.replaceAllDurably(mapOf(STATE_KEY to legacyRaw))
                    } catch (_: GeneralSecurityException) {
                        false
                    }
                if (migrated) runCatching { preferences.edit().remove(STATE_KEY).commit() }
                decoded
            }
            legacyStored.isFailure || preferences.contains(STATE_KEY) -> NotificationProfilesState()
            else -> seedPresets(context)
        }
    }

    private fun seedPresets(context: Context): NotificationProfilesState {
        val seeded =
            runCatching {
                val names = NotificationProfilePresetNames.from(context)
                NotificationProfilesState(notificationProfilePresets(names, clock()), presetsSeeded = true)
            }.getOrNull() ?: return NotificationProfilesState()
        runCatching { secureStore.write(STATE_KEY, encodeProfiles(seeded).toString()) }
        return seeded
    }

    companion object {
        const val PREFERENCES_NAME = "whitenoise.notification_profiles"
        const val SECURE_PREFERENCES_NAME = "whitenoise.notification_profiles.keystore"
        private const val KEY_ALIAS = "whitenoise.notification_profiles.aes_gcm.v1"
        private const val STATE_KEY = "state.v1"
        private val instanceLock = Any()
        private var instance: Pair<Context, Lazy<NotificationProfilePreferences>>? = null
        private val keyProviders = SecureStoreKeyProviderHolder(KEY_ALIAS)

        private fun createSecureStore(
            appContext: Context,
            legacyPreferences: SharedPreferences,
        ): KeystoreSecureStore {
            val defaultLegacy = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            val isDefault = legacyPreferences === defaultLegacy
            return KeystoreSecureStore(
                context = if (isDefault) appContext else null,
                fileName = SECURE_PREFERENCES_NAME,
                keyProvider = keyProviders.current,
                cacheReads = true,
                backingPreferences = if (isDefault) null else legacyPreferences,
            )
        }

        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) = keyProviders.install(provider)

        /**
         * The process store for [context]'s application. Loading reads and may write preferences, so it runs
         * outside [instanceLock]: callers for the same application wait on that application's load alone, and a
         * stalled load for one application never blocks a lookup for another.
         */
        fun forContext(context: Context): NotificationProfilePreferences {
            val app = context.applicationContext
            val store =
                synchronized(instanceLock) {
                    instance?.takeIf { it.first === app }?.second
                        ?: lazy { NotificationProfilePreferences(app) }.also { instance = app to it }
                }
            return store.value
        }
    }
}

internal fun normalizedChat(chat: NotificationProfileChat): NotificationProfileChat {
    val groupIdHex = chat.groupIdHex.trim().lowercase(Locale.ROOT)
    return chat.copy(groupIdHex = groupIdHex)
}

internal fun normalizedPerson(person: NotificationProfilePerson): NotificationProfilePerson {
    val accountIdHex = person.accountIdHex.trim().lowercase(Locale.ROOT)
    return person.copy(accountIdHex = accountIdHex)
}

private fun NotificationProfilesState.withoutExpiredManual(nowMs: Long): NotificationProfilesState {
    val live =
        when (val choice = manual) {
            is NotificationProfileManual.On ->
                choice.takeIf {
                    (choice.untilMs == null || choice.untilMs > nowMs) && profiles.any { it.id == choice.profileId }
                }
            is NotificationProfileManual.Paused -> choice.takeIf { it.untilMs > nowMs }
            null -> null
        }
    return if (live == manual) this else copy(manual = live)
}
