package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.work.testing.WorkManagerTestInitHelper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.NotificationScenario
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ScopedSettingsRecoveryTest {
    private val context = RuntimeEnvironment.getApplication()
    private val preferences = context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE)
    private val blocked = StateRecords.accountSummary("blocked", "aa".repeat(32))
    private val available = StateRecords.accountSummary("available", "bb".repeat(32))
    private val blockedScope = SettingScope.Account(SettingOwner(blocked.label, blocked.accountIdHex))

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    @Test
    fun deviceDefaultCanBeClearedWhileARefreshStartsDuringLegacyImport() =
        runBlocking {
            val key = WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT
            assertTrue(preferences.edit().putBoolean(key, true).commit())
            lateinit var state: WhiteNoiseAppState
            val refreshed = AtomicBoolean(false)
            val hooked =
                object : SharedPreferences by preferences {
                    override fun getAll(): MutableMap<String, *> {
                        val raw = preferences.all
                        return object : MutableMap<String, Any?> by raw.toMutableMap() {
                            override fun get(key: String): Any? {
                                if (key == WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT &&
                                    refreshed.compareAndSet(false, true)
                                ) {
                                    state.accountListLifetime.advance()
                                }
                                return raw[key]
                            }
                        }
                    }
                }
            fixture(hooked).use { fixture ->
                state = fixture.appState
                state.scopedSettings.set(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device, true).getOrThrow()
                assertTrue(state.resolveSetting(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device).value)
                fixture.update(SettingScope.Device, null) {
                    !preferences.contains(key) &&
                        state.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device) == null
                }
                assertTrue("the account refresh started during the decoder's read", refreshed.get())
                assertNull(state.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device))
                assertFalse(state.resolveSetting(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device).value)
            }
        }

    @Test
    fun deviceSaveDoesNotRequireAnotherAccountsMigrationCommit() =
        runBlocking {
            val migration = WideGroupMessagesPreferences.migration
            val key = WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT
            assertTrue(preferences.edit().putBoolean(key, true).commit())
            fixture(failingAccountMarker()).use { fixture ->
                val state = fixture.appState
                state.publishRefreshedAccountList(Result.success(listOf(blocked)))
                fixture.update(SettingScope.Device, false) {
                    state.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device) == false
                }
                assertTrue(state.migrateScopedSettings().isFailure)
                assertFalse(state.scopedSettings.migrated(migration, blockedScope))
                assertFalse(preferences.contains(key))
                assertEquals(false, state.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, SettingScope.Device))
            }
        }

    @Test
    fun accountDefaultCanBeClearedBeforeLegacyChatChoicesImport() =
        runBlocking {
            val raw = "${WideGroupMessagesPreferences.CHAT_KEY_PREFIX}${blocked.label}:${"12".repeat(32)}"
            assertTrue(preferences.edit().putBoolean(raw, true).commit())
            fixture(failingAccountMarker()).use { fixture ->
                val state = fixture.appState
                state.publishRefreshedAccountList(Result.success(listOf(blocked)))
                fixture.update(blockedScope, true) {
                    state.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, blockedScope) == true
                }
                fixture.update(blockedScope, null) {
                    state.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, blockedScope) == null
                }
                assertTrue(preferences.contains(raw))
                assertFalse(state.resolveSetting(WIDE_GROUP_MESSAGES_SETTING, blockedScope).value)
            }
        }

    @Test
    fun chatClearUsesTheUpdatedOwnerListBeforeRetiringSharedLegacyData() =
        runBlocking {
            val twin = available.copy(label = " ${blocked.label} ")
            val group = "12".repeat(32)
            val scope = SettingScope.Chat(blockedScope.owner, group)
            val twinScope = SettingScope.Chat(SettingOwner(twin.label, twin.accountIdHex), group)
            val rawKey = "${WideGroupMessagesPreferences.CHAT_KEY_PREFIX}${blocked.label}:$group"
            assertTrue(preferences.edit().putBoolean(rawKey, true).commit())
            var duringDecode: (() -> Unit)? = null
            val hooked =
                object : SharedPreferences by preferences {
                    override fun getAll(): MutableMap<String, *> {
                        val raw = preferences.all.toMutableMap()
                        return object : MutableMap<String, Any?> by raw {
                            override val entries: MutableSet<MutableMap.MutableEntry<String, Any?>>
                                get() {
                                    val publish = duringDecode
                                    duringDecode = null
                                    publish?.invoke()
                                    return raw.entries
                                }
                        }
                    }
                }
            fixture(hooked).use { fixture ->
                val state = fixture.appState
                state.migrateScopedSettings(emptyList()).getOrThrow()
                state.publishRefreshedAccountList(Result.success(listOf(blocked)))
                state.scopedSettings.set(WIDE_GROUP_MESSAGES_SETTING, scope, true).getOrThrow()
                duringDecode = {
                    state.accountListLifetime.advance {
                        state.publishRefreshedAccountList(Result.success(listOf(blocked, twin)))
                    }
                }
                fixture.update(scope, null) {
                    !preferences.contains(rawKey) && state.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, scope) == null
                }
                assertEquals(true, state.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, twinScope))
                assertFalse(state.resolveSetting(WIDE_GROUP_MESSAGES_SETTING, scope).value)
            }
        }

    @Test
    fun postWipeReportsBlockedSurvivorAndColdStartUsesAnotherAccount() =
        runBlocking {
            val failing = AtomicBoolean(false)
            val readOnly = StateRecords.accountSummary("read-only", "cc".repeat(32), localSigning = false)
            fixture(failingScopedRemoval(failing), listOf(readOnly, blocked, available)).use { fixture ->
                val state = fixture.appState
                state.recordFailedWipe(failing)
                failing.set(true)
                val none =
                    fixture.runOnMainLooperPumping {
                        state.nextActiveAfterWipe(listOf(blocked), wipedRef = "former-active", inView = null)
                    }
                assertNull(none)
                assertEquals(AppText.Resource(R.string.wipe_outcome_local_wipe_incomplete), state.toast?.detail)
                val notification = NotificationScenario.target(accountRef = blocked.label, groupIdHex = "12".repeat(32))
                state.notificationOpenPriority.beginRoute(requestId = 1, target = notification, stageColdStart = true)
                fixture.bootstrap()
                assertEquals(AppPhase.Ready, state.phase)
                assertEquals(available.label, state.activeAccountRef)
                assertTrue(state.readAccountWipeCleanup { pendingFor(blocked.label) }?.removed == true)
                assertFalse(state.clearWipedDrafts(blocked.label, reportFailure = false))
                failing.set(false)
                assertTrue(state.clearWipedDrafts(blocked.label))
                assertNull(state.scopedSettings.explicit(WIDE_GROUP_MESSAGES_SETTING, blockedScope))
            }
        }

    private fun failingAccountMarker(): SharedPreferences {
        val refused = ScopedPreferenceKey.encode(blockedScope, WideGroupMessagesPreferences.migration.markerId)
        return object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor {
                val editor = preferences.edit()
                return object : SharedPreferences.Editor by editor {
                    private var writesRefusedMarker = false

                    override fun putString(
                        key: String?,
                        value: String?,
                    ): SharedPreferences.Editor =
                        apply {
                            writesRefusedMarker = writesRefusedMarker || key == refused
                            editor.putString(key, value)
                        }

                    override fun commit(): Boolean = editor.commit() && !writesRefusedMarker
                }
            }
        }
    }

    @Test
    fun coldStartShowsPendingCleanupAndRetryOpensTheAccount() =
        runBlocking {
            val failing = AtomicBoolean(false)
            fixture(failingScopedRemoval(failing), listOf(blocked)).use { fixture ->
                val state = fixture.appState
                state.recordFailedWipe(failing)
                fixture.bootstrap()
                val failed = state.phase as AppPhase.Failed
                assertEquals(AppText.Resource(R.string.wipe_outcome_local_wipe_incomplete), failed.error.message)
                assertTrue(state.readAccountWipeCleanup { pendingFor(blocked.label) }?.removed == true)
                failing.set(false)
                fixture.retryBootstrap()
                assertEquals(AppPhase.Ready, state.phase)
                assertEquals(blocked.label, state.activeAccountRef)
                assertNull(state.readAccountWipeCleanup { pendingFor(blocked.label) })
            }
        }

    @Test
    fun newerSelectionOwnsStartupWhenTheBlockedAttemptFinishes() =
        runBlocking {
            val failing = AtomicBoolean(false)
            val cleaning = CompletableDeferred<Unit>()
            val projecting = CompletableDeferred<Unit>()
            val resumeCleanup = CountDownLatch(1)
            val resumeProjection = CountDownLatch(1)
            val accountReads = AtomicInteger()
            val alternate = StateRecords.accountSummary("fallback", "cc".repeat(32))
            val observed =
                failingScopedRemoval(failing) {
                    cleaning.complete(Unit)
                    check(resumeCleanup.await(FIXTURE_AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                }
            fixture(
                observed,
                listOf(blocked, alternate, available),
                onListAccounts = { accountReads.incrementAndGet() },
                onPresentedChatList = { label ->
                    if (label == available.label) {
                        projecting.complete(Unit)
                        check(resumeProjection.await(FIXTURE_AWAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS))
                    }
                    emptyList()
                },
            ).use { fixture ->
                val state = fixture.appState
                state.recordFailedWipe(failing)
                fixture.runWithMainLooperPumping {
                    withTimeout(FIXTURE_AWAIT_TIMEOUT_MS) {
                        coroutineScope {
                            val startup = async { state.bootstrap() }
                            try {
                                cleaning.await()
                                val retiring = state.accountSwitchHandoff.capture()
                                val newer = async(Dispatchers.Main.immediate) { state.setActiveAccount(available.label) }
                                while (state.accountSwitchHandoff.isCurrent(retiring)) yield()
                                resumeCleanup.countDown()
                                projecting.await()
                                assertNull(
                                    "startup completed before the newer projection",
                                    withTimeoutOrNull(1_000) { startup.await() },
                                )
                                assertEquals(AppPhase.Bootstrapping, state.phase)
                                resumeProjection.countDown()
                                assertTrue(newer.await())
                                startup.await()
                            } finally {
                                resumeCleanup.countDown()
                                resumeProjection.countDown()
                            }
                        }
                    }
                }
                assertEquals(AppPhase.Ready, state.phase)
                assertEquals(available.label, state.activeAccountRef)
                assertTrue(state.readAccountWipeCleanup { pendingFor(blocked.label) }?.removed == true)
                val settledReads = accountReads.get()
                fixture.bootstrap()
                assertEquals("a subsequent bootstrap must reuse the completed activation", settledReads, accountReads.get())
            }
        }

    private suspend fun WhiteNoiseAppState.recordFailedWipe(failing: AtomicBoolean) {
        scopedSettings.set(WIDE_GROUP_MESSAGES_SETTING, blockedScope, true).getOrThrow()
        assertTrue(
            accountWipeCleanupJournal().record(
                AccountWipeCleanup(blocked.label, blocked.accountIdHex, removed = true),
            ),
        )
        failing.set(true)
    }

    private fun failingScopedRemoval(
        failing: AtomicBoolean,
        onFailure: () -> Unit = {},
    ): SharedPreferences {
        val refused = ScopedPreferenceKey.encode(blockedScope, WIDE_GROUP_MESSAGES_SETTING.id)
        return object : SharedPreferences by preferences {
            override fun edit(): SharedPreferences.Editor {
                val editor = preferences.edit()
                return object : SharedPreferences.Editor by editor {
                    private var removesRefusedKey = false

                    override fun remove(key: String?): SharedPreferences.Editor =
                        apply {
                            removesRefusedKey = removesRefusedKey || key == refused
                            editor.remove(key)
                        }

                    override fun commit(): Boolean {
                        val saved = editor.commit()
                        if (!removesRefusedKey || !failing.get()) return saved
                        onFailure()
                        return false
                    }
                }
            }
        }
    }

    private fun fixture(
        hostPreferences: SharedPreferences,
        accounts: List<AccountSummaryFfi> = emptyList(),
        onListAccounts: (() -> Unit)? = null,
        onPresentedChatList: ((String) -> List<ChatListRowFfi>)? = null,
    ) = NotificationBootstrapTestFixture(
        context,
        accounts = accounts,
        initialActiveAccountRef = accounts.firstOrNull()?.label,
        emitStartupNotification = false,
        hostPreferences = hostPreferences,
        onListAccountsAfterStart = onListAccounts,
        onPresentedChatList = onPresentedChatList,
    )

    private suspend fun NotificationBootstrapTestFixture.update(
        scope: SettingScope,
        value: Boolean?,
        applied: () -> Boolean,
    ) {
        runWithMainLooperPumping {
            appState.updateSetting(WIDE_GROUP_MESSAGES_SETTING, scope, value)
            withTimeout(FIXTURE_AWAIT_TIMEOUT_MS) {
                while (!applied()) delay(1)
            }
        }
    }
}
