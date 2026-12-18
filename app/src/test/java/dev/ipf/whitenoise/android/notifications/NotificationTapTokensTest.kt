package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.audio.awaitSignal
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.state.AccountResidueMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NotificationTapTokensTest {
    /** Creating the intent router leaves token storage unopened until a notification needs it. */
    @Test
    fun tokenStorageOpensOnFirstUse() {
        var opens = 0
        val prefs = InMemorySharedPreferences()
        val tokens =
            NotificationTapTokens(
                openPreferences = { prefs.also { opens++ } },
                randomBytes = ::fillBytes,
            )
        assertEquals(0, opens)

        val token = tokens.tokenFor("invite-key", ACCOUNT)
        assertTrue(tokens.isValid("invite-key", token))
        assertEquals(1, opens)
    }

    @Test
    fun existingTokenDoesNotScanPreferencesForPruning() {
        val prefs = InMemorySharedPreferences()
        val tokens = tokenStore(prefs)
        val token = tokens.tokenFor("invite-key", ACCOUNT)
        prefs.allReadCount.set(0)

        assertEquals(token, tokens.tokenFor("invite-key", ACCOUNT))

        assertEquals(0, prefs.allReadCount.get())
    }

    @Test
    fun concurrentFirstUseReturnsOneStoredToken() {
        val prefs = InMemorySharedPreferences()
        val generated = AtomicInteger()
        val tokens =
            List(8) {
                NotificationTapTokens(
                    prefs,
                    randomBytes = { bytes -> bytes.fill(generated.incrementAndGet().toByte()) },
                )
            }
        val ready = CountDownLatch(tokens.size)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(tokens.size)
        try {
            val futures =
                tokens.map { tokenStore ->
                    executor.submit<String> {
                        ready.countDown()
                        start.await()
                        tokenStore.tokenFor("new-conversation", ACCOUNT)
                    }
                }
            ready.awaitSignal()
            start.countDown()
            val returned = futures.map { it.get(5, TimeUnit.SECONDS) }.toSet()

            assertEquals(1, returned.size)
            assertTrue(tokens.first().isValid("new-conversation", returned.single()))
            assertEquals(1, generated.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun removeDeletesTokenAndTimestamp() {
        var now = 100L
        val prefs = InMemorySharedPreferences()
        val tokens = tokenStore(prefs) { now++ }

        val token = tokens.tokenFor("invite-key", ACCOUNT)
        assertTrue(tokens.isValid("invite-key", token))

        tokens.remove("invite-key")

        assertFalse(tokens.isValid("invite-key", token))
        assertFalse(prefs.contains(NotificationTapTokens.storageKey("invite-key")))
        assertFalse(prefs.contains(NotificationTapTokens.storageTimeKey("invite-key")))
    }

    @Test
    fun tokenStorePrunesOldestEntriesAtCap() {
        var now = 100L
        val prefs = InMemorySharedPreferences()
        val tokens = tokenStore(prefs) { now++ }
        val newestKey = "invite-${NotificationTapTokens.MAX_STORED_TOKENS + 1}"
        val newestToken =
            (0..NotificationTapTokens.MAX_STORED_TOKENS + 1)
                .associate { index ->
                    val key = "invite-$index"
                    key to tokens.tokenFor(key, ACCOUNT)
                }.getValue(newestKey)

        assertEquals(NotificationTapTokens.MAX_STORED_TOKENS, prefs.tokenEntryCount())
        assertFalse(tokens.isValid("invite-0", "abcdefghijklmnop"))
        assertTrue(tokens.isValid(newestKey, newestToken))
    }

    @Test
    fun reusingTokenTouchesEntryBeforePruning() {
        var now = 100L
        val prefs = InMemorySharedPreferences()
        val tokens = tokenStore(prefs) { now++ }
        val firstToken = tokens.tokenFor("invite-0", ACCOUNT)
        val secondToken = tokens.tokenFor("invite-1", ACCOUNT)
        repeat(NotificationTapTokens.MAX_STORED_TOKENS - 2) { index ->
            tokens.tokenFor("invite-${index + 2}", ACCOUNT)
        }

        assertEquals(firstToken, tokens.tokenFor("invite-0", ACCOUNT))
        tokens.tokenFor("overflow", ACCOUNT)

        assertTrue(tokens.isValid("invite-0", firstToken))
        assertFalse(tokens.isValid("invite-1", secondToken))
        assertEquals(NotificationTapTokens.MAX_STORED_TOKENS, prefs.tokenEntryCount())
    }

    @Test
    fun tokenValidationUsesConstantTimeByteComparison() {
        val source = notificationTapTokensSource().readText()
        val validation = source.functionBody("isValid")

        assertTrue("tap tokens must use MessageDigest.isEqual", "MessageDigest.isEqual(" in validation)
        assertFalse("tap tokens must not use String.equals", "expected ==" in validation)
    }

    @Test
    fun tokenValidationRejectsUnexpectedSizeAndAlphabetBeforeComparison() {
        val prefs = InMemorySharedPreferences()
        val tokens = tokenStore(prefs)
        val token = tokens.tokenFor("invite-key", ACCOUNT)

        assertEquals(32, token.length)
        assertTrue(tokens.isValid("invite-key", token))
        assertFalse(tokens.isValid("invite-key", token.dropLast(1)))
        assertFalse(tokens.isValid("invite-key", token + "a"))
        assertFalse(tokens.isValid("invite-key", "!" + token.drop(1)))
        assertFalse(tokens.isValid("invite-key", "\u00e9".repeat(32)))
        assertFalse(tokens.isValid("invite-key", "a".repeat(1_000_000)))

        prefs
            .edit()
            .putString(NotificationTapTokens.storageKey("invite-key"), "a".repeat(1_000_000))
            .apply()
        assertFalse(tokens.isValid("invite-key", token))
    }

    @Test
    fun removeAccountsDropsTheDepartedAccountsTokensAndOwnerlessOnesOnWipe() {
        val prefs = InMemorySharedPreferences()
        val tokens = tokenStore(prefs)
        val leaving = tokens.tokenFor("leaving-card", ACCOUNT)
        val staying = tokens.tokenFor("staying-card", OTHER_ACCOUNT)
        prefs
            .edit()
            .putString(NotificationTapTokens.storageKey("legacy-card"), leaving)
            .apply()

        tokens.removeAccounts(AccountResidueMatch.departing(ACCOUNT, accountId = null))

        assertFalse(tokens.isValid("leaving-card", leaving))
        assertFalse("a token issued before owners were recorded", tokens.isValid("legacy-card", leaving))
        assertTrue(tokens.isValid("staying-card", staying))
        assertEquals("the staying token, its time and its owner", 3, prefs.all.size)
    }

    @Test
    fun legacyValidationRequiresTheAccountTheTokenWasIssuedFor() {
        val tokens = tokenStore()
        val token = tokens.tokenFor("shortcut-key", ACCOUNT)

        assertTrue(tokens.isValidForTarget("shortcut-key", token, targetFor(ACCOUNT)))
        assertFalse(tokens.isValidForTarget("shortcut-key", token, targetFor(OTHER_ACCOUNT)))
        assertFalse(tokens.isValidForTarget("shortcut-key", "a".repeat(32), targetFor(ACCOUNT)))
        assertFalse(tokens.isValidForTarget("unknown-key", token, targetFor(ACCOUNT)))
    }

    @Test
    fun legacyValidationRejectsATokenWithoutARecordedOwner() {
        val prefs = InMemorySharedPreferences()
        val tokens = tokenStore(prefs)
        val token = tokens.tokenFor("issued-card", ACCOUNT)
        prefs.edit().putString(NotificationTapTokens.storageKey("ownerless-card"), token).apply()

        assertTrue(tokens.isValid("ownerless-card", token))
        assertFalse(tokens.isValidForTarget("ownerless-card", token, targetFor(ACCOUNT)))
    }

    private fun targetFor(account: String): NotificationTarget {
        val kind = NotificationTargetKind.MESSAGE
        return NotificationTarget(account, "group-1", null, kind)
    }

    private fun fillBytes(bytes: ByteArray) {
        bytes.indices.forEach { bytes[it] = it.toByte() }
    }

    private fun notificationTapTokensSource(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/notifications/NotificationTapTokens.kt"),
            File("app/src/main/java/dev/ipf/whitenoise/android/notifications/NotificationTapTokens.kt"),
        ).firstOrNull(File::exists) ?: error("Missing NotificationTapTokens.kt")

    private fun tokenStore(
        prefs: InMemorySharedPreferences = InMemorySharedPreferences(),
        nowMillis: () -> Long = System::currentTimeMillis,
    ) = NotificationTapTokens(prefs, randomBytes = ::fillBytes, nowMillis = nowMillis)

    private fun InMemorySharedPreferences.tokenEntryCount(): Int =
        all.keys.count { key ->
            key.startsWith("tap_") && !key.startsWith("tap_time_")
        }

    private companion object {
        const val ACCOUNT = "account-leaving"
        const val OTHER_ACCOUNT = "account-staying"
    }
}
