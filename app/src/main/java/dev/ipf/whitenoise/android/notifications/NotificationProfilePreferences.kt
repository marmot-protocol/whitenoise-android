package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.SharedPreferences
import androidx.annotation.VisibleForTesting
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import dev.ipf.whitenoise.android.state.AndroidKeystoreSecretKeyProvider
import dev.ipf.whitenoise.android.state.KeystoreSecureStore
import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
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

/** Recheck an upcoming transition periodically to pick up changes to the wall clock and zone. */
private const val DISPLAY_TRANSITION_MAX_WAIT_MS = 60_000L

/**
 * Device-local notification profiles (#3601): names, schedules, VIP people, and allowed chat ids, with the user's
 * latest manual on/off choice. Persisted encrypted at rest via [KeystoreSecureStore] with one-way migration from
 * legacy plaintext preferences. Reads are in memory so the notification gate can consult it synchronously; every
 * write commits durably before publishing and returns false on failure.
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

    /** One presentation ticker for started collectors. Notification delivery evaluates the current rules directly. */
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
                    val scheduled = profileState.profiles.any { it.schedule?.enabled == true }
                    if (!timedManual && !scheduled) break
                    val next = nextNotificationProfileTransitionMs(profileState, nowMs, zone)
                    val waitMs =
                        if (next != null) {
                            (next - nowMs).coerceIn(1L, DISPLAY_TRANSITION_MAX_WAIT_MS)
                        } else {
                            DISPLAY_TRANSITION_MAX_WAIT_MS
                        }
                    delay(waitMs)
                }
            }.distinctUntilChanged()
            .shareIn(displayScope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)
    }

    /** The profile in force now, if any. */
    fun active(
        nowMs: Long = clock(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): ActiveNotificationProfile? = activeNotificationProfile(_state.value, nowMs, zone)

    /**
     * Inserts or replaces [profile] by id; call off the main thread. Rejects a blank name, an enabled invalid
     * schedule or an eleventh profile. A pause ends only when this save changes a schedule whose old or new
     * window is open now, so that edit applies at once while other edits keep the paused window quiet.
     */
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
                    (schedule != null && schedule.enabled && !schedule.isValid) ||
                    (isNew && current.profiles.size >= MAX_NOTIFICATION_PROFILES)
            if (invalid) return@mutate null
            val saved =
                profile.copy(
                    name = name,
                    allowedChats = profile.allowedChats.map(::normalizedChat).toSet(),
                    allowedPeople = profile.allowedPeople.map(::normalizedPerson).toSet(),
                    emoji = normalizedNotificationProfileEmoji(profile.emoji),
                )
            val others = current.profiles.map { if (it.id == saved.id) saved else it }
            val profiles = if (isNew) current.profiles + saved else others
            val previous = current.profiles.firstOrNull { it.id == saved.id }?.schedule
            val endsPause =
                current.manual is NotificationProfileManual.Paused &&
                    previous != saved.schedule &&
                    listOfNotNull(previous, saved.schedule).any { scheduleWindowContaining(it, nowMs, zone) != null }
            current.copy(profiles = profiles, manual = if (endsPause) null else current.manual)
        }

    /** Removes [profileId] and any manual choice that names it; call off the main thread. */
    fun delete(profileId: String): Boolean =
        mutate { current ->
            if (current.profiles.none { it.id == profileId }) return@mutate null
            val manual = current.manual.takeUnless { it is NotificationProfileManual.On && it.profileId == profileId }
            current.copy(profiles = current.profiles.filterNot { it.id == profileId }, manual = manual)
        }

    /** Turns [profileId] on until [untilMs], or until turned off when null; call off the main thread. */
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

    /**
     * Turns profiles off now; call off the main thread. Inside an open scheduled window the schedules pause
     * until the latest open window ends, so the next window still starts on time.
     */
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

    /** Shows or hides the chat-list profile button; call off the main thread. */
    fun setShowInChatList(show: Boolean): Boolean = mutate { it.copy(showInChatList = show) }

    /** Records whether the Quick Settings tile is in the user's panel, so the add offer can step aside. */
    fun setTileAdded(added: Boolean): Boolean = mutate { it.copy(tileAdded = added) }

    /**
     * Drops allowed chats and people of local accounts that no longer exist; profiles themselves stay. Commits
     * durably before publishing.
     */
    fun retainAccounts(accountRefs: Collection<String>) {
        val retained = accountRefs.toSet()
        removeMatchingAccounts(throwOnCommitFailure = false) { it !in retained }
    }

    /**
     * Account residue reconciliation hook: durably removes allowed chats and people belonging to any account
     * accepted by [match]. Throws on commit failure so reconciliation retries on the next account list.
     */
    fun removeAccounts(match: AccountResidueMatch) {
        removeMatchingAccounts(throwOnCommitFailure = true) { match.label(it) }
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
            val profiles =
                current.profiles.map { profile ->
                    profile.copy(
                        allowedChats = profile.allowedChats.filterTo(HashSet()) { !removeAccount(it.accountRef) },
                        allowedPeople = profile.allowedPeople.filterTo(HashSet()) { !removeAccount(it.accountRef) },
                    )
                }
            val updated = current.copy(profiles = profiles)
            val legacyPresent = preferences.contains(STATE_KEY)
            if (updated == current && !legacyPresent) return
            val committed = persistDurablyLocked(updated)
            if (!committed) {
                check(!throwOnCommitFailure) { "notification profile cleanup not saved" }
                return
            }
            if (legacyPresent) {
                val legacyRemoved = preferences.edit().remove(STATE_KEY).commit()
                if (!legacyRemoved) {
                    check(!throwOnCommitFailure) { "legacy notification profile cleanup not saved" }
                    return
                }
            }
            _state.value = updated
        }
    }

    /** Retries a failed initial Keystore load before any write so recovery never overwrites stored profiles. */
    private fun ensureLoadedLocked(): Boolean =
        if (!loadFailed) {
            true
        } else {
            val reloaded = load(appContext)
            if (!loadFailed) _state.value = reloaded
            !loadFailed
        }

    /** Applies [change] to the current state and commits it; a null result rejects the change. */
    private fun mutate(change: (NotificationProfilesState) -> NotificationProfilesState?): Boolean =
        synchronized(mutationLock) {
            if (!ensureLoadedLocked()) return@synchronized false
            val current = _state.value
            val updated = change(current)?.withoutExpiredManual(clock()) ?: return@synchronized false
            val committed = persistDurablyLocked(updated)
            if (committed) {
                if (preferences.contains(STATE_KEY)) preferences.edit().remove(STATE_KEY).commit()
                _state.value = updated
            }
            committed
        }

    private fun persistDurablyLocked(state: NotificationProfilesState): Boolean =
        try {
            secureStore.replaceAllDurably(mapOf(STATE_KEY to encodeProfiles(state).toString()))
        } catch (_: GeneralSecurityException) {
            false
        }

    /**
     * Reads the stored state from the encrypted store, migrating any legacy plaintext entry one-way and removing
     * the legacy key with `commit()`. Only a state that was never stored gets the starter profiles; unreadable state
     * fails open to no profiles and is left untouched, so it never turns into a fresh seed.
     */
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
            if (preferences.contains(STATE_KEY)) {
                runCatching { preferences.edit().remove(STATE_KEY).commit() }
            }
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
                if (migrated) {
                    runCatching { preferences.edit().remove(STATE_KEY).commit() }
                }
                decoded
            }
            legacyStored.isFailure || preferences.contains(STATE_KEY) -> NotificationProfilesState()
            else -> seedPresets(context)
        }
    }

    /** Stores the starter profiles encrypted with the seeded marker. */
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
        private var instance: Pair<Context, NotificationProfilePreferences>? = null

        @Volatile
        private var keyProvider: SecureStoreKeyProvider = AndroidKeystoreSecretKeyProvider(KEY_ALIAS)

        private fun createSecureStore(
            appContext: Context,
            legacyPreferences: SharedPreferences,
        ): KeystoreSecureStore {
            val defaultLegacy = appContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            return if (legacyPreferences === defaultLegacy) {
                KeystoreSecureStore(appContext, SECURE_PREFERENCES_NAME, keyProvider, cacheReads = true)
            } else {
                KeystoreSecureStore(
                    context = null,
                    fileName = SECURE_PREFERENCES_NAME,
                    keyProvider = keyProvider,
                    cacheReads = true,
                    backingPreferences = legacyPreferences,
                )
            }
        }

        /** Robolectric cannot load Android Keystore; production always uses its Keystore-backed key. */
        @VisibleForTesting
        internal fun installKeyProvider(provider: SecureStoreKeyProvider?) {
            keyProvider = provider ?: AndroidKeystoreSecretKeyProvider(KEY_ALIAS)
        }

        /**
         * The one store of this process, shared by the app, the notification gate and the Quick Settings tile so
         * a change from any of them is seen by all. Keyed by application context, like the other shared stores.
         */
        fun forContext(context: Context): NotificationProfilePreferences {
            val app = context.applicationContext
            return synchronized(instanceLock) {
                instance?.takeIf { it.first === app }?.second
                    ?: NotificationProfilePreferences(app)
                        .also { instance = app to it }
            }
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
            is NotificationProfileManual.On -> {
                val unexpired = choice.untilMs == null || choice.untilMs > nowMs
                choice.takeIf { unexpired && profiles.any { it.id == choice.profileId } }
            }
            is NotificationProfileManual.Paused -> choice.takeIf { it.untilMs > nowMs }
            null -> null
        }
    return if (live == manual) this else copy(manual = live)
}
