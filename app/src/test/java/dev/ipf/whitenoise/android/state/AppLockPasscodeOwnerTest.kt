package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.PasscodeChallengeHostState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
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
    private var boot = 1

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
            boot++
            now = 5_000L
            val afterReboot = owner()
            assertEquals(PasscodeVerifyOutcome.LockedOut(20_000L), afterReboot.verifyAttempt("615029"))
            now += 20_000L
            assertEquals(PasscodeVerifyOutcome.Verified, afterReboot.verifyAttempt("615029"))
            assertEquals(PasscodeStoreStatus.Ready(AppLockPasscodeKind.Pin, 0, 0L, false), owner().readStatus())
        }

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
            val preferences = FailFirstCommit(backing)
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

    @Test
    fun decomposedPassphraseUsesTheSameLengthRuleAtSetupAndUnlock() =
        runBlocking {
            val subject = owner()
            val decomposed = "\u1100\u1161\u11a8".repeat(90)
            assertTrue(subject.saveNewPasscode(decomposed, AppLockPasscodeKind.Passphrase))
            assertEquals(PasscodeVerifyOutcome.Verified, subject.verifyAttempt(decomposed))
            assertEquals(PasscodeVerifyOutcome.Verified, subject.verifyAttempt("각".repeat(90)))
        }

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

    private fun controller(
        prefs: SharedPreferences,
        timestampWrite: (AppLockBaseline) -> Unit = {},
    ) = AppLockController(
        context = context,
        preferences = prefs,
        scope = CoroutineScope(Dispatchers.Unconfined),
        persistSetting = {},
        timestampWrite = timestampWrite,
        persistenceDispatcher = Dispatchers.Unconfined,
        appInForeground = { true },
        stopSpeaking = {},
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

    private fun store() =
        KeystoreSecureStore(
            context = context,
            fileName = "passcode-owner-test",
            keyProvider =
                object : SecureStoreKeyProvider {
                    override fun secretKey(): SecretKey = encryptionKey
                },
            rollbackOnFailedCommit = true,
        )

    private fun owner() =
        AppLockPasscodeOwner(
            store = store(),
            hmacProvider = hmac,
            crypto = AppLockPasscodeCrypto(hmac, iterations = AppLockPasscodeCrypto.MIN_ITERATIONS),
            elapsedRealtime = { now },
            ioDispatcher = Dispatchers.Unconfined,
            bootCount = { boot },
        )

    private class FailFirstCommit(
        private val backing: SharedPreferences,
    ) : SharedPreferences by backing {
        private var reportFailure = true

        override fun edit(): SharedPreferences.Editor {
            val editor = backing.edit()
            return object : SharedPreferences.Editor by editor {
                override fun putBoolean(
                    key: String,
                    value: Boolean,
                ): SharedPreferences.Editor =
                    apply {
                        editor.putBoolean(key, value)
                    }

                override fun putString(
                    key: String,
                    value: String?,
                ): SharedPreferences.Editor =
                    apply {
                        editor.putString(key, value)
                    }

                override fun commit(): Boolean {
                    val committed = editor.commit()
                    if (!reportFailure) return committed
                    reportFailure = false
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
