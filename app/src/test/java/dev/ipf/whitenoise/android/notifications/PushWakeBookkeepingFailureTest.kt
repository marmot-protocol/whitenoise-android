package dev.ipf.whitenoise.android.notifications

import android.content.SharedPreferences
import dev.ipf.whitenoise.android.diagnostics.PerformanceTrigger
import dev.ipf.whitenoise.android.state.AccountCatchUpResult
import dev.ipf.whitenoise.android.state.KeystoreSecureStore
import dev.ipf.whitenoise.android.state.NotificationBootstrapTestFixture
import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
import dev.ipf.whitenoise.android.state.launchCatchUpAccounts
import dev.ipf.whitenoise.android.state.runPushWakeRecoveryAttempt
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.IOException
import java.security.GeneralSecurityException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Verifies that best-effort durable bookkeeping failures never mask recovery outcomes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PushWakeBookkeepingFailureTest : PushWakeDeliveryTestBase() {
    /** Locked encrypted storage defers startup draining and preserves the exact wake for later recovery. */
    @Test
    fun unavailableKeyDefersStartupWithoutLosingThePendingWake() =
        runBlocking {
            val unavailable = AtomicBoolean(false)
            val store = PushTokenStore(unavailableKeyPreferences("push-wake-unavailable-key", unavailable))
            val nativeCatchUps = AtomicInteger(0)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = app,
                    emitStartupNotification = false,
                    onCatchUpAccounts = { nativeCatchUps.incrementAndGet() },
                )
            withPushWakeFixture(store, fixture, onBeforeCleanup = { unavailable.set(false) }) {
                fixture.bootstrap()
                fixture.replacePushTokenStore(store)
                assertTrue(store.recordPendingPushWakeCatchUp())
                val generation = store.pendingPushWakeCatchUpGeneration()
                val phase = fixture.appState.phase
                unavailable.set(true)

                val drained =
                    fixture.runWithMainLooperPumping {
                        fixture.appState.ensureNotificationRuntimeStarted()
                    }

                assertFalse(drained)
                fixture.appState.pushWakeRecovery.schedulePendingPushWakeCatchUpDrain()
                assertEquals(phase, fixture.appState.phase)
                val callsBeforeRejectedWake = nativeCatchUps.get()
                val rejectedWake =
                    fixture.runWithMainLooperPumping {
                        launchRejectedPushWake(fixture)
                    }
                assertFalse(rejectedWake.succeeded)
                assertEquals(callsBeforeRejectedWake, nativeCatchUps.get())
                assertTrue(
                    fixture.runWithMainLooperPumping { fixture.appState.launchCatchUpAccounts().await() }.succeeded,
                )
                assertFalse(store.registrationAllowed())
                unavailable.set(false)
                assertEquals(generation, store.pendingPushWakeCatchUpGeneration())
                assertTrue(
                    fixture.runWithMainLooperPumping {
                        fixture.appState.ensureNotificationRuntimeStarted()
                    },
                )
                assertFalse(store.pushWakeCatchUpPending())
            }
        }

    /** A token commit followed by Keystore loss cannot escape the launched marker-write coroutine. */
    @Test
    fun tokenRotationSurvivesKeyLossBeforePendingSyncCommit() =
        runBlocking {
            val unavailable = AtomicBoolean(false)
            val preferences = unavailableKeyPreferences("rotation-key-race", unavailable)
            val store =
                PushTokenStore(
                    object : SharedPreferences by preferences {
                        override fun edit(): SharedPreferences.Editor {
                            val editor = preferences.edit()
                            return object : SharedPreferences.Editor by editor {
                                override fun putString(
                                    name: String,
                                    value: String?,
                                ): SharedPreferences.Editor = apply { editor.putString(name, value) }

                                override fun apply() {
                                    editor.apply()
                                    unavailable.set(true)
                                }
                            }
                        }
                    },
                )
            val fixture = NotificationBootstrapTestFixture(app, emitStartupNotification = false)
            try {
                fixture.bootstrap()
                fixture.replacePushTokenStore(store)
                ShadowLog.clear()
                fixture.appState.onPushTokenRotated("rotated-token")
                fixture.runWithMainLooperPumping {
                    withTimeout(5_000L) {
                        while (
                            ShadowLog.getLogsForTag("PushTokenStorage").none { it.msg == "lifecycle_work_deferred" }
                        ) {
                            delay(5L)
                        }
                    }
                }
                assertTrue(fixture.upsertedPushTokens.isEmpty())
                unavailable.set(false)
                assertEquals("rotated-token", store.lastToken())
                assertFalse(store.nativePushRegistrationSyncPending())
            } finally {
                unavailable.set(false)
                fixture.close()
            }
        }

    /** Concurrent acknowledgement cannot replace runtime failure with a bookkeeping assertion. */
    @Test
    fun clearedWakeDuringRuntimeFailurePreservesRecoveryFailure() =
        runBlocking {
            val store = PushTokenStore.create(app)
            val fixture =
                NotificationBootstrapTestFixture(
                    context = app,
                    emitStartupNotification = false,
                    onCatchUpAccounts = {
                        store.clearPendingPushWakeCatchUp()
                        throw IOException("synthetic runtime failure")
                    },
                )
            withPushWakeFixture(store, fixture) {
                store.recordPendingPushWakeCatchUp()

                val failure =
                    runCatching {
                        fixture.runWithMainLooperPumping { fixture.appState.runPushWakeRecoveryAttempt() }
                    }.exceptionOrNull()

                assertEquals("push wake account catch-up incomplete", failure?.message)
                assertFalse(store.pushWakeCatchUpPending())
            }
        }

    /** A failed completion commit leaves the durable wake pending and reports persistence failure. */
    @Test
    fun failedCompletionCommitDoesNotEscapeRecovery() =
        runBlocking {
            val preferences = clearedPreferences(app, "push-wake-failed-completion")
            val baseStore = PushTokenStore(preferences)
            val failingCompletion =
                interceptPreferenceCommits(preferences) { record, commit ->
                    val fails =
                        "push_wake_attempts" in record.removed &&
                            "push_wake_retry_at" in record.removed &&
                            "pending_push_wake_catch_up_generation" !in record.removed
                    if (fails) false else commit()
                }
            val fixture = NotificationBootstrapTestFixture(app, emitStartupNotification = false, onCatchUpAccounts = {})
            try {
                withPushWakeFixture(baseStore, fixture) {
                    fixture.bootstrap()
                    baseStore.recordPendingPushWakeCatchUp()
                    fixture.replacePushTokenStore(PushTokenStore(failingCompletion))
                    withPushWakeDiagnostics {
                        val recovery = runCatching { fixture.awaitPushDrain(100L) }

                        assertEquals("push wake account catch-up incomplete", recovery.exceptionOrNull()?.message)
                        assertTrue(baseStore.pushWakeCatchUpPending())
                        assertEquals(1, baseStore.pushWakeAttempts())
                        assertPersistenceFailureLogged()
                    }
                }
            } finally {
                preferences.edit().clear().commit()
            }
        }

    /** A failed admission commit remains rejected while emitting its privacy-safe failure phase. */
    @Test
    fun failedAdmissionCommitIsRejectedAndDiagnosed() =
        runBlocking {
            val preferences = clearedPreferences(app, "push-wake-failed-admission")
            val baseStore = PushTokenStore(preferences)
            val failingAdmission =
                interceptPreferenceCommits(preferences) { record, commit ->
                    if ("push_wake_attempts" in record.putInts) false else commit()
                }
            try {
                assertTrue(baseStore.recordPendingPushWakeCatchUp())
                withPushWakeDiagnostics {
                    val budget =
                        PushWakeAttemptBudget(
                            store = PushTokenStore(failingAdmission),
                            storageDispatcher = Dispatchers.Unconfined,
                            nowMs = { 1_000L },
                        )

                    assertEquals(PushWakeAdmission.Rejected, budget.reserve())
                    assertTrue(baseStore.pushWakeCatchUpPending())
                    assertEquals(0, baseStore.pushWakeAttempts())
                    assertPersistenceFailureLogged()
                }
            } finally {
                baseStore.clearPendingPushWakeCatchUp()
                preferences.edit().clear().commit()
            }
        }

    /** A failed stale-identity restore is diagnosed without escaping non-cancellable settlement. */
    @Test
    fun failedStaleIdentityRestoreDoesNotThrow() =
        runBlocking {
            val preferences = clearedPreferences(app, "push-wake-failed-restore")
            val baseStore = PushTokenStore(preferences)
            var clearCommitted = false
            val failingRestore =
                interceptPreferenceCommits(preferences) { record, commit ->
                    val key = "pending_push_wake_catch_up_generation"
                    if (clearCommitted && key in record.putLongs) {
                        false
                    } else {
                        commit().also { committed -> if (committed && key in record.removed) clearCommitted = true }
                    }
                }
            try {
                val gate = StorageDispatchGate("push-wake-failed-restore-test", heldDispatches = setOf(2))
                val fixture =
                    NotificationBootstrapTestFixture(
                        context = app,
                        emitStartupNotification = false,
                        onCatchUpAccounts = { gate.markNativeReturned() },
                        pushWakeStorageDispatcher = gate.dispatcher,
                    )
                withGatedPushWakeFixture(gate, baseStore, fixture) {
                    fixture.bootstrap()
                    baseStore.recordPendingPushWakeCatchUp()
                    fixture.replacePushTokenStore(PushTokenStore(failingRestore))
                    withPushWakeDiagnostics {
                        val recovery = async { runCatching { fixture.awaitPushDrain(100L) } }
                        gate.awaitDispatch(2)
                        fixture.advanceNetworkIdentityOnMain()
                        gate.release(2)

                        val failure = withTimeout(5_000L) { recovery.await() }.exceptionOrNull()
                        assertEquals("push wake account catch-up incomplete", failure?.message)
                        assertPersistenceFailureLogged()
                    }
                }
            } finally {
                preferences.edit().clear().commit()
            }
        }

    /** Keeps a scripted key separate from app startup's rule-owned encrypted store. */
    private fun unavailableKeyPreferences(
        name: String,
        unavailable: AtomicBoolean,
    ): PushTokenPreferences {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return PushTokenPreferences(
            KeystoreSecureStore(
                app,
                name,
                object : SecureStoreKeyProvider {
                    override fun secretKey(): SecretKey {
                        if (unavailable.get()) throw GeneralSecurityException("scripted unavailable key")
                        return key
                    }
                },
            ),
            Any(),
        )
    }

    /** Invokes the production push-wake admission path without another lifecycle trigger. */
    private suspend fun launchRejectedPushWake(fixture: NotificationBootstrapTestFixture): AccountCatchUpResult {
        val recovery = fixture.appState.pushWakeRecovery
        val launch =
            recovery.javaClass
                .getDeclaredMethod(
                    "launchAccountCatchUp",
                    java.lang.Long::class.java,
                    PerformanceTrigger::class.java,
                    Boolean::class.javaPrimitiveType,
                ).apply { isAccessible = true }

        @Suppress("UNCHECKED_CAST")
        val work = launch.invoke(recovery, null, PerformanceTrigger.PUSH_WAKE, true) as Deferred<AccountCatchUpResult>
        return work.await()
    }

    /** Confirms the failure is reported without inspecting account or message identifiers. */
    private fun assertPersistenceFailureLogged() {
        assertTrue(ShadowLog.getLogsForTag("WNPerf").any { "phase=push_persistence_failed" in it.msg })
    }
}
