package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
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
