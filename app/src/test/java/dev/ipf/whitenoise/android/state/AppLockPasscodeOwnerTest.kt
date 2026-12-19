package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import android.hardware.biometrics.BiometricPrompt
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.notifications.PinnedConversationNavigation
import dev.ipf.whitenoise.android.notifications.PinnedConversationTokens
import dev.ipf.whitenoise.android.notifications.PinnedShortcutTapGate
import dev.ipf.whitenoise.android.notifications.setPinnedConversationTestKey
import dev.ipf.whitenoise.android.ui.common.PasscodeBiometricFrameworkOutcome
import dev.ipf.whitenoise.android.ui.common.PasscodeChallengeHostState
import dev.ipf.whitenoise.android.ui.common.passcodeBiometricErrorOutcome
import dev.ipf.whitenoise.android.ui.devices.CredentialOutcome
import dev.ipf.whitenoise.android.ui.devices.DeviceLinkCredentialPrompt
import dev.ipf.whitenoise.android.ui.devices.requestConsentCredential
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppLockPasscodeOwnerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val encryptionKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val hmac = TestHmacProvider()
    private var now = 90_000L
    private var boot: Int? = 1

    /** Only elapsed time from a known boot may reduce the stored retry wait. */
    @Test
    fun retryWaitSurvivesProcessRestartAndReboot() =
        runBlocking {
            val subject = owner()
            assertTrue(subject.saveNewPasscode("615029", AppLockPasscodeKind.Pin))
            repeat(5) { attempt ->
                val result = subject.verifyAttempt("102938") as PasscodeVerifyOutcome.Incorrect
                assertEquals(attempt + 1, result.failedAttempts)
            }
            now += 10_000L
            assertEquals(PasscodeVerifyOutcome.LockedOut(20_000L), owner().verifyAttempt("615029"))
            subject.checkpointLockoutOnBackground()
            boot = 2
            now = 5_000L
            val afterReboot = owner()
            assertEquals(PasscodeVerifyOutcome.LockedOut(20_000L), afterReboot.verifyAttempt("615029"))
            now += 20_000L
            assertEquals(PasscodeVerifyOutcome.Verified, afterReboot.verifyAttempt("615029"))
            assertEquals(PasscodeStoreStatus.Ready(AppLockPasscodeKind.Pin, 0, 0L, false), owner().readStatus())
        }

    /** Neither an absent device key nor a malformed record may permit an unlock. */
    @Test
    fun unreadableVerifierOrMissingKeyDoesNotReportReady() =
        runBlocking {
            val subject = owner()
            assertTrue(subject.saveNewPasscode("615029", AppLockPasscodeKind.Pin))
            hmac.available = false
            assertEquals(PasscodeStoreStatus.StorageUnavailable, subject.readStatus())
            assertEquals(PasscodeVerifyOutcome.StorageUnavailable, subject.verifyAttempt("615029"))
            hmac.available = true
            store().write(AppLockPasscodeOwner.KEY_MAC, "invalid")
            assertEquals(PasscodeStoreStatus.StorageUnavailable, subject.readStatus())
            assertEquals(PasscodeVerifyOutcome.StorageUnavailable, subject.verifyAttempt("615029"))
        }

    /** Canonical equivalents match while leading and trailing spaces stay significant. */
    @Test
    fun passphrasePreservesSpacesAndNormalizesUnicode() =
        runBlocking {
            val subject = owner()
            assertTrue(subject.saveNewPasscode(" café ☕ ", AppLockPasscodeKind.Passphrase))
            assertTrue(subject.verifyAttempt("café ☕") is PasscodeVerifyOutcome.Incorrect)
            assertTrue(subject.markBiometricInvalidated())
            assertEquals(PasscodeVerifyOutcome.Verified, subject.verifyAttempt(" cafe\u0301 ☕ "))
            assertEquals(PasscodeStoreStatus.Ready(AppLockPasscodeKind.Passphrase, 0, 0L, true), subject.readStatus())
        }

    /** A failed disable must leave a usable passcode and a locked policy. */
    @Test
    fun failedPolicyWriteKeepsTheVerifierAndRestoresThePriorSetting() =
        runBlocking {
            val subject = owner()
            assertTrue(subject.saveNewPasscode("615029", AppLockPasscodeKind.Pin))
            val backing = context.getSharedPreferences("passcode-policy-test", Context.MODE_PRIVATE)
            val requiredKey = AppLockController.REQUIRE_APP_UNLOCK_KEY
            val methodKey = AppLockPasscodeController.APP_LOCK_METHOD_KEY
            assertTrue(
                backing
                    .edit()
                    .putBoolean(requiredKey, true)
                    .putString(methodKey, "passcode")
                    .commit(),
            )
            val preferences = FailingCommits(backing)
            var covered = false
            val controller =
                AppLockPasscodeController(
                    preferences = preferences,
                    scope = this,
                    persistenceDispatcher = Dispatchers.Unconfined,
                    owner = subject,
                    initialRequired = true,
                    onPolicyUncertain = { covered = true },
                )
            assertFalse(controller.disableLock { error("Failed policy write must not apply") })
            assertFalse(covered)
            assertTrue(backing.getBoolean(requiredKey, false))
            assertEquals("passcode", backing.getString(methodKey, null))
            assertEquals(PasscodeVerifyOutcome.Verified, subject.verifyAttempt("615029"))
        }

    /** Seed a live 30-second wait with a boot counter that can become available later. */
    private suspend fun beginWaitWithoutBootCount(): Pair<AppLockPasscodeOwner, FailingCommits> {
        boot = null
        val prefs = FailingCommits(context.getSharedPreferences("no-boot", Context.MODE_PRIVATE), failuresLeft = 0)
        val subject = owner(prefs)
        assertTrue(subject.saveNewPasscode("615029", AppLockPasscodeKind.Pin))
        repeat(5) { assertTrue(subject.verifyAttempt("102938") is PasscodeVerifyOutcome.Incorrect) }
        return subject to prefs
    }

    /** Failed reservation and checkpoint writes cannot restart the wait. */
    @Test
    fun failedThrottleWritesNeverRestartTheWait() =
        runBlocking {
            val (subject, prefs) = beginWaitWithoutBootCount()
            now += 10_000L
            prefs.failuresLeft = 1
            subject.checkpointLockoutOnBackground()
            assertEquals(PasscodeVerifyOutcome.LockedOut(20_000L), subject.verifyAttempt("615029"))
            now += 20_000L
            prefs.failuresLeft = 1
            assertEquals(PasscodeVerifyOutcome.StorageUnavailable, subject.verifyAttempt("615029"))
            assertEquals(PasscodeVerifyOutcome.Verified, subject.verifyAttempt("615029"))
        }

    /** Recovering the boot count cannot restart a wait, including when its first write fails. */
    @Test
    fun intermittentBootCountKeepsTheOriginalDeadline() =
        runBlocking {
            val (subject, prefs) = beginWaitWithoutBootCount()
            now += 10_000L
            boot = 2
            prefs.failuresLeft = 1
            assertEquals(PasscodeStoreStatus.StorageUnavailable, subject.readStatus())
            boot = null
            assertEquals(PasscodeVerifyOutcome.LockedOut(20_000L), subject.verifyAttempt("615029"))
            boot = 2
            assertEquals(PasscodeVerifyOutcome.LockedOut(20_000L), subject.verifyAttempt("615029"))
            boot = null
            now += 20_000L
            assertEquals(PasscodeVerifyOutcome.Verified, subject.verifyAttempt("615029"))
        }

    /** Two failed commits leave an uncertain policy. A new process must verify the persisted policy. */
    @Test
    fun uncertainPolicyStaysCoveredUntilRestartAndFreshVerification() =
        runBlocking {
            val prefs = FailingCommits(passcodePreferences(), failuresLeft = 2)
            val lock = controller(prefs)
            assertFalse(lock.disableAppLock())
            assertTrue(lock.screenVisible)
            assertTrue(lock.passcode.storageUnavailable)
            assertEquals(AppLockMethod.Corrupt, lock.method)
            assertFalse(lock.foregroundWorkAllowed)
            assertFalse(lock.notificationActionsAllowed)
            assertEquals(PasscodeVerifyOutcome.StorageUnavailable, lock.submitPasscodeUnlock("615029"))
            val restarted = controller(prefs)
            restarted.prewarmBaselineIfUnset(AppLockBaseline.Expired)
            restarted.onAppForegrounded(now)
            assertTrue(restarted.screenVisible)
            assertEquals(PasscodeVerifyOutcome.Verified, restarted.submitPasscodeUnlock("615029"))
            assertFalse(restarted.screenVisible)
        }

    /** Biometric preparation, verification and key cleanup share one worker dispatcher. */
    @Test
    fun biometricOperationsStayOffTheCallerThread() =
        runBlocking {
            val caller = Thread.currentThread()
            var deletedOn: Thread? = null
            val passcode =
                AppLockPasscodeController(
                    preferences = passcodePreferences(),
                    scope = this,
                    persistenceDispatcher = Dispatchers.IO,
                    owner = owner(),
                    initialRequired = true,
                    deleteBiometricKey = { deletedOn = Thread.currentThread() },
                )
            assertTrue(passcode.withBiometricKey { Thread.currentThread() !== caller })
            assertTrue(passcode.updateBiometricEnabled(false))
            assertTrue(deletedOn != null && deletedOn !== caller)
        }

    /** Distinguish an intentional dismissal from an unusable biometric sensor. */
    @Test
    fun biometricFailuresAreVisibleUnlessDismissed() {
        val unavailable = PasscodeBiometricFrameworkOutcome.Unavailable
        val cancelled = PasscodeBiometricFrameworkOutcome.Cancelled
        assertEquals(unavailable, passcodeBiometricErrorOutcome(BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT))
        assertEquals(unavailable, passcodeBiometricErrorOutcome(BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE))
        assertEquals(cancelled, passcodeBiometricErrorOutcome(BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED))
        assertEquals(cancelled, passcodeBiometricErrorOutcome(BiometricPrompt.BIOMETRIC_ERROR_CANCELED))
    }

    /** A valid Hangul phrase can exceed twice the normalized limit in UTF-16 code units. */
    @Test
    fun decomposedPassphraseUsesTheSameLengthRuleAtSetupAndUnlock() =
        runBlocking {
            val subject = owner()
            val decomposed = "\u1100\u1161\u11a8".repeat(90)
            assertTrue(subject.saveNewPasscode(decomposed, AppLockPasscodeKind.Passphrase))
            assertEquals(PasscodeVerifyOutcome.Verified, subject.verifyAttempt(decomposed))
            assertEquals(PasscodeVerifyOutcome.Verified, subject.verifyAttempt("각".repeat(90)))
        }

    /** Simulate an older device-lock preference write finishing after passcode setup. */
    @Test
    fun legacyOffWriteCannotDisableAConfiguredPasscodeOnRestart() =
        runBlocking {
            val prefs = context.getSharedPreferences("legacy-write", Context.MODE_PRIVATE)
            assertFalse(prefs.appLockRequired())
            assertTrue(controller(prefs).enablePasscodeLock("615029", AppLockPasscodeKind.Pin))
            assertTrue(prefs.edit().putBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, false).commit())
            assertTrue(prefs.appLockRequired())
            val restarted = controller(prefs)
            assertTrue(restarted.usesPasscodeCover)
            restarted.prewarmBaselineIfUnset(AppLockBaseline.Expired)
            restarted.onAppForegrounded(now)
            assertTrue(restarted.screenVisible)
            assertFalse(restarted.notificationActionsAllowed)
        }

    /** Restoring the key must not restore the previous unlocked session. */
    @Test
    fun recoveringStorageDuringGraceStillRequiresFreshAuthentication() =
        runBlocking {
            val writes = mutableListOf<AppLockBaseline>()
            val lock = controller(passcodePreferences()) { writes.add(it) }
            lock.prewarmBaselineIfUnset(AppLockBaseline(now, now))
            hmac.available = false
            lock.onAppForegrounded(now)
            assertTrue(lock.screenVisible)
            assertEquals(AppLockBaseline.Expired, writes.last())
            hmac.available = true
            now++
            lock.onAppForegrounded(now)
            assertFalse(lock.passcode.storageUnavailable)
            assertTrue(lock.screenVisible)
            assertFalse(lock.notificationActionsAllowed)
            assertEquals(PasscodeVerifyOutcome.Verified, lock.submitPasscodeUnlock("615029"))
            assertTrue(lock.foregroundWorkAllowed)
        }

    /** Revoke the shortcut while keeping the typed challenge bound to one action. */
    @Test
    fun invalidatedBiometricAllowsTypedPasscodeForTheSameActionOnce() =
        runBlocking {
            val lock = controller(passcodePreferences())
            lock.prewarmBaselineIfUnset(AppLockBaseline(now, now))
            lock.onAppForegrounded(now)
            assertTrue(lock.foregroundWorkAllowed)
            val host = PasscodeChallengeHostState(lock)
            var completions = 0
            host.request(R.string.app_lock_passcode_auth_title, allowBiometricShortcut = true) { completions++ }
            val request = checkNotNull(host.active)
            assertTrue(lock.passcode.biometricEnabled)
            lock.passcode.handleBiometricInvalidated {}
            assertFalse(lock.passcode.permitsBiometricSuccess(request.generation))
            assertEquals(PasscodeVerifyOutcome.Verified, lock.passcode.verifyPasscode("615029"))
            host.complete(request)
            host.complete(request)
            assertEquals(1, completions)
        }

    /** Failed attempts grow from a short delay to one hour and saturate even at the counter limit. */
    @Test
    fun retryScheduleCapsWithoutWrappingTheCounter() {
        val throttle = AppLockPasscodeThrottle()
        var state = AppLockPasscodeThrottleState()
        val waits = listOf(0L, 0L, 0L, 0L, 30_000L, 60_000L, 300_000L, 900_000L, 1_800_000L, 3_600_000L)
        for (wait in waits) {
            state = throttle.reserveAttempt(state, now, boot)
            assertEquals(wait, state.lockoutRemainingMillis)
            now += wait
        }
        val capped = throttle.reserveAttempt(state.copy(failedAttempts = Int.MAX_VALUE), now, boot)
        assertEquals(Int.MAX_VALUE, capped.failedAttempts)
        assertEquals(3_600_000L, capped.lockoutRemainingMillis)
    }

    /** Unknown boot identity permits progress in one process without crediting a restart as elapsed time. */
    @Test
    fun missingBootCounterUsesOneMonotonicCountdownPerProcess() {
        val throttle = AppLockPasscodeThrottle()
        val record = throttle.reserveAttempt(AppLockPasscodeThrottleState(failedAttempts = 4), now, null)
        throttle.onThrottlePersisted(record)
        now += 10_000L
        assertEquals(20_000L, throttle.evaluate(record, now, null).remainingMillis)
        assertEquals(30_000L, AppLockPasscodeThrottle().evaluate(record, now, null).remainingMillis)
        val checkpoint = checkNotNull(throttle.checkpoint(record, now, null))
        throttle.onThrottlePersisted(checkpoint)
        now += 20_000L
        assertEquals(0L, throttle.evaluate(checkpoint, now, null).remainingMillis)
        assertEquals(20_000L, AppLockPasscodeThrottle().evaluate(checkpoint, now, null).remainingMillis)
    }

    /** A correct answer to an old request cannot authorize work after backgrounding, even during grace. */
    @Test
    fun sensitiveActionDoesNotSurviveTheForegroundThatRequestedIt() =
        runBlocking {
            val lock = controller(passcodePreferences())
            lock.prewarmBaselineIfUnset(AppLockBaseline(now, now))
            lock.onAppForegrounded(now)
            val host = PasscodeChallengeHostState(lock)
            var dismissed = false
            host.request(
                R.string.app_lock_passcode_auth_title,
                allowBiometricShortcut = false,
                onDismiss = { dismissed = true },
            ) { error("Previous foreground must not authorize this action") }
            val request = checkNotNull(host.active)
            assertEquals(PasscodeVerifyOutcome.Verified, lock.passcode.verifyPasscode("615029"))
            lock.onAppBackgrounded(now, now)
            lock.onAppForegrounded(now)
            assertTrue(lock.foregroundWorkAllowed)
            host.complete(request)
            assertTrue(dismissed)
        }

    /** A slow initial save must lock the new foreground even if it returned before the commit. */
    @Test
    fun leavingDuringSetupRequiresTheNewPasscodeOnReturn() =
        runTest {
            val prefs = context.getSharedPreferences("lock-setup", Context.MODE_PRIVATE)
            val lock = controller(prefs, StandardTestDispatcher(testScheduler))
            lock.onAppForegrounded(now)
            val save =
                async(start = CoroutineStart.UNDISPATCHED) {
                    lock.enablePasscodeLock("615029", AppLockPasscodeKind.Pin)
                }
            assertFalse(lock.required)
            lock.onAppBackgrounded(now, now)
            lock.onAppForegrounded(now)
            save.cancel()
            save.join()
            assertTrue(save.isCancelled)
            assertTrue(lock.usesPasscodeCover)
            assertTrue(lock.screenVisible)
            assertFalse(lock.foregroundWorkAllowed)
            assertFalse(lock.notificationActionsAllowed)
        }

    /** The notification write gate must close at the exact grace boundary, before resuming the UI. */
    @Test
    fun backgroundPasscodeGraceExpiresWithoutAScreenTransition() =
        runBlocking {
            var foreground = true
            val lock = controller(passcodePreferences(), foreground = { foreground })
            assertTrue(lock.notificationContentHidden)
            lock.prewarmBaselineIfUnset(AppLockBaseline(now, now))
            lock.onAppForegrounded(now)
            assertFalse(lock.notificationContentHidden)
            foreground = false
            lock.onAppBackgrounded(now, now)
            now += AppLockDelay.FiveMinutes.delayMillis - 1L
            assertFalse(lock.notificationContentHidden)
            now++
            assertFalse(lock.screenVisible)
            assertTrue(lock.notificationContentHidden)
        }

    /** Preserve ongoing speech only through a valid, previously verified background grace period. */
    @Test
    fun returningDuringVerifiedGraceKeepsAudioUntilExpiry() =
        runBlocking {
            var foreground = true
            var stops = 0
            val lock = controller(passcodePreferences(), foreground = { foreground }, onStopSpeaking = { stops++ })
            lock.prewarmBaselineIfUnset(AppLockBaseline(now, now))
            lock.onAppForegrounded(now)
            val before = stops
            foreground = false
            lock.onAppBackgrounded(now, now)
            foreground = true
            now += 1_000L
            lock.onAppForegrounded(now)
            assertEquals(before, stops)
            assertTrue(lock.foregroundWorkAllowed)
            foreground = false
            lock.onAppBackgrounded(now, now)
            foreground = true
            now += 300_000L
            lock.onAppForegrounded(now)
            assertTrue(lock.screenVisible)
            assertTrue(stops > before)
        }

    /** A device without a screen lock must still require the app passcode for incoming links. */
    @Test
    fun incomingDeviceLinkRequiresTheAppPasscode() =
        runBlocking {
            val lock = controller(passcodePreferences())
            lock.prewarmBaselineIfUnset(AppLockBaseline(now, now))
            lock.onAppForegrounded(now)
            val host = PasscodeChallengeHostState(lock)
            val outcomes = mutableListOf<CredentialOutcome>()
            requestConsentCredential(DeviceLinkCredentialPrompt(null), lock, host, { true }) { outcomes.add(it) }
            val superseded = checkNotNull(host.active)
            host.cancel()
            requestConsentCredential(DeviceLinkCredentialPrompt(null), lock, host, { true }) { outcomes.add(it) }
            host.complete(superseded)
            assertTrue(outcomes.isEmpty())
            val request = checkNotNull(host.active)
            assertEquals(PasscodeVerifyOutcome.Verified, lock.passcode.verifyPasscode("615029"))
            host.complete(request)
            assertEquals(listOf(CredentialOutcome.Verified), outcomes)
        }

    /** A held pin consumes the settled decision once, even though passcode reads always suspend. */
    @Test
    fun pinnedConversationReplaysOnceForGraceAndForExpiredLock() =
        runTest {
            setPinnedConversationTestKey(encryptionKey)
            try {
                val tokens = PinnedConversationTokens.create(context)
                val token = checkNotNull(tokens.issue("account-a", "ab".repeat(16)))
                val intent = PinnedConversationNavigation.intent(context, token)
                val lock = controller(passcodePreferences(), StandardTestDispatcher(testScheduler))
                lock.prewarmBaselineIfUnset(AppLockBaseline(now, now))
                val gate =
                    PinnedShortcutTapGate(
                        lockDecision = { pinnedShortcutLockDecision(lock.screenVisible, lock.evaluationPending) },
                        activeAccount = { "account-a" },
                        evaluationPending = { lock.evaluationPending },
                        evaluateForeground = { lock.maybeShowForForeground(now, now) },
                        appContext = context,
                    )
                for (expired in listOf(false, true)) {
                    assertTrue(gate.hold(intent))
                    testScheduler.runCurrent()
                    var deliveries = 0
                    val job =
                        gate.replayWhenDecided(this) { replay ->
                            deliveries++
                            assertFalse(gate.hold(replay))
                            assertEquals(expired, lock.screenVisible)
                        }
                    testScheduler.runCurrent()
                    job.cancel()
                    assertEquals(1, deliveries)
                    assertFalse(lock.evaluationPending)
                    now += 300_001L
                }
            } finally {
                setPinnedConversationTestKey(null)
            }
        }

    /** Seed a live verifier with biometric consent and a nonzero grace period. */
    private suspend fun passcodePreferences(): SharedPreferences {
        assertTrue(owner().saveNewPasscode("615029", AppLockPasscodeKind.Pin))
        val prefs = context.getSharedPreferences("passcode-foreground", Context.MODE_PRIVATE)
        assertTrue(
            prefs
                .edit()
                .putBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, true)
                .putString(AppLockPasscodeController.APP_LOCK_METHOD_KEY, AppLockMethod.Passcode.preferenceValue)
                .putBoolean(AppLockPasscodeController.APP_LOCK_PASSCODE_BIOMETRIC_KEY, true)
                .putString(AppLockController.APP_LOCK_DELAY_KEY, AppLockDelay.FiveMinutes.preferenceValue)
                .commit(),
        )
        return prefs
    }

    /** Run probes synchronously with a fixed clock and no Android screen lock. */
    private fun controller(
        prefs: SharedPreferences,
        persistence: CoroutineDispatcher = Dispatchers.Unconfined,
        foreground: () -> Boolean = { true },
        onStopSpeaking: () -> Unit = {},
        timestampWrite: (AppLockBaseline) -> Unit = {},
    ) = AppLockController(
        context = context,
        preferences = prefs,
        scope = CoroutineScope(Dispatchers.Unconfined),
        persistSetting = {},
        timestampWrite = timestampWrite,
        persistenceDispatcher = persistence,
        appInForeground = foreground,
        stopSpeaking = onStopSpeaking,
        presentNotice = {},
        resumeForegroundWork = {},
        resumeDeferredWork = {},
        onUnlockSucceeded = {},
        onScreenShown = {},
        elapsedRealtime = { now },
        currentTimeMillis = { now },
        probeCredentialAvailability = { AppLockCredentialAvailability.ConfirmedUnavailable },
        passcodeOwner = owner(),
    )

    /** Reuse a test encryption key across simulated process restarts. */
    private fun store(prefs: SharedPreferences? = null) =
        KeystoreSecureStore(
            context = context,
            fileName = "passcode-owner-test",
            keyProvider =
                object : SecureStoreKeyProvider {
                    override fun secretKey(): SecretKey = encryptionKey
                },
            backingPreferences = prefs,
            rollbackOnFailedCommit = true,
        )

    /** Create a fresh verifier owner over the same encrypted preferences and boot counter. */
    private fun owner(prefs: SharedPreferences? = null) =
        AppLockPasscodeOwner(
            store = store(prefs),
            hmacProvider = hmac,
            crypto = AppLockPasscodeCrypto(hmac, iterations = AppLockPasscodeCrypto.MIN_ITERATIONS),
            elapsedRealtime = { now },
            ioDispatcher = Dispatchers.Unconfined,
            bootCount = { boot },
        )

    private class FailingCommits(
        private val backing: SharedPreferences,
        var failuresLeft: Int = 1,
    ) : SharedPreferences by backing {
        override fun edit(): SharedPreferences.Editor {
            val editor = backing.edit()
            return object : SharedPreferences.Editor by editor {
                override fun putBoolean(
                    key: String,
                    value: Boolean,
                ): SharedPreferences.Editor = apply { editor.putBoolean(key, value) }

                override fun putString(
                    key: String,
                    value: String?,
                ): SharedPreferences.Editor = apply { editor.putString(key, value) }

                /** Model a preferences failure after the in-memory snapshot has already changed. */
                override fun commit(): Boolean {
                    val committed = editor.commit()
                    if (failuresLeft == 0) return committed
                    failuresLeft--
                    return false
                }
            }
        }
    }

    private class TestHmacProvider : PasscodeHmacProvider {
        var available = true

        override fun sign(
            data: ByteArray,
            createIfMissing: Boolean,
        ): ByteArray =
            Mac.getInstance("HmacSHA256").run {
                check(available || createIfMissing)
                available = true
                init(SecretKeySpec(ByteArray(32) { 17 }, "HmacSHA256"))
                doFinal(data)
            }

        override fun deleteKey() {
            available = false
        }

        override fun hasKey(): Boolean = available
    }
}
