package dev.ipf.whitenoise.android.state

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.security.GeneralSecurityException
import javax.crypto.AEADBadTagException
import javax.crypto.SecretKey

/** Release regression: a public source outside the editable-relay allowlist reaches native deletion. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class KeystoreSecureStoreTest {
    private lateinit var context: Context
    private lateinit var key: SecretKey

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.deleteSharedPreferences(FILE)
        key = testAesKey()
    }

    private fun store(secret: SecretKey = key) = KeystoreSecureStore(context, FILE, fixedKeyProvider(secret))

    private fun cachingStore(p: SecureStoreKeyProvider) = KeystoreSecureStore(context, FILE, p, cacheReads = true)

    private fun prefs() = context.privatePrefs(FILE)

    private fun putRawPayload(value: String) = prefs().edit().putString("payload", value).commit()

    private fun flipPayloadByte(offsetFromStart: Int) {
        val raw = Base64.decode(prefs().getString("payload", null)!!, Base64.NO_WRAP)
        val index = if (offsetFromStart >= 0) offsetFromStart else raw.size + offsetFromStart
        raw[index] = (raw[index].toInt() xor 0x01).toByte()
        putRawPayload(Base64.encodeToString(raw, Base64.NO_WRAP))
    }

    @Test
    fun writesRoundTripAcrossInstances() {
        store().write("a", "first")
        store().write("b", "second")
        assertEquals(mapOf("a" to "first", "b" to "second"), store().readAll())
    }

    @Test
    fun emptyStoreReadsAsEmptyRatherThanFailing() {
        assertEquals(emptyMap<String, String>(), store().readAll())
    }

    @Test
    fun nullValueRemovesTheEntry() {
        val subject = store()
        subject.write("a", "first")
        subject.write("b", "second")
        subject.write("a", null)
        assertEquals(mapOf("b" to "second"), store().readAll())
    }

    @Test
    fun putAllDurablyMergesAndReportsSuccess() {
        store().write("keep", "value")
        assertTrue(store().putAllDurably(mapOf("x" to "1", "y" to "2")))
        assertEquals(mapOf("keep" to "value", "x" to "1", "y" to "2"), store().readAll())
    }

    @Test
    fun nonBase64PayloadSurfacesAsASecurityFailureRatherThanCrashing() {
        putRawPayload("!!! not base64 !!!")
        assertThrows(GeneralSecurityException::class.java) { store().readAll() }
        assertThrows(GeneralSecurityException::class.java) { store().write("a", "b") }
    }

    @Test
    fun emptyPayloadStringSurfacesAsASecurityFailure() {
        putRawPayload("")
        assertThrows(GeneralSecurityException::class.java) { store().readAll() }
    }

    @Test
    fun logicalKeyNamesAreNotStoredInTheClear() {
        store().write("group-id-abcdef", "draft text")
        val raw = prefs().all
        assertEquals(setOf("payload"), raw.keys)
        val sealed = raw.getValue("payload").toString()
        assertTrue("key name leaked", !sealed.contains("group-id-abcdef"))
        assertTrue("value leaked", !sealed.contains("draft text"))
    }

    @Test
    fun aDifferentKeyCannotDecryptThePayload() {
        store().write("a", "first")
        assertThrows(GeneralSecurityException::class.java) { store(testAesKey()).readAll() }
    }

    @Test
    fun tamperedCiphertextIsRejectedByTheAuthenticationTag() {
        store().write("a", "first")
        flipPayloadByte(IV_BYTES + 1)
        assertThrows(AEADBadTagException::class.java) { store().readAll() }
    }

    @Test
    fun tamperedIvIsRejectedByTheAuthenticationTag() {
        store().write("a", "first")
        flipPayloadByte(0)
        assertThrows(AEADBadTagException::class.java) { store().readAll() }
    }

    @Test
    fun truncatedPayloadIsRejected() {
        putRawPayload("AAAA")
        assertThrows(GeneralSecurityException::class.java) { store().readAll() }
    }

    @Test
    fun clearDropsEverything() {
        store().write("a", "first")
        store().clear()
        assertEquals(emptyMap<String, String>(), store().readAll())
    }

    @Test
    fun cachingStoreOpensAnUnchangedPayloadOnce() {
        store().write("a", "first")
        val provider = TestCountingKeyProvider(key)
        val subject = cachingStore(provider)
        repeat(5) { assertEquals(mapOf("a" to "first"), subject.readAll()) }
        assertEquals(1, provider.uses)
    }

    @Test
    fun defaultStoreOpensThePayloadOnEveryRead() {
        store().write("a", "first")
        val provider = TestCountingKeyProvider(key)
        val subject = KeystoreSecureStore(context, FILE, provider)
        repeat(3) { subject.readAll() }
        assertEquals(3, provider.uses)
    }

    @Test
    fun cachingStoresWithOneKeyProviderShareAnOpen() {
        store().write("a", "first")
        val provider = TestCountingKeyProvider(key)
        repeat(4) { assertEquals(mapOf("a" to "first"), cachingStore(provider).readAll()) }
        assertEquals(1, provider.uses)
    }

    @Test
    fun cachingStoreSeesAWriteMadeThroughAnotherStore() {
        store().write("a", "first")
        val provider = TestCountingKeyProvider(key)
        val subject = cachingStore(provider)
        subject.readAll()
        store().write("a", "second")
        assertEquals(mapOf("a" to "second"), subject.readAll())
        assertEquals(2, provider.uses)
    }

    @Test
    fun cachingStoreReadsItsOwnWritesWithoutOpeningThem() {
        val provider = TestCountingKeyProvider(key)
        val subject = cachingStore(provider)
        subject.write("a", "first")
        assertEquals(mapOf("a" to "first"), subject.readAll())
        assertTrue(subject.putAllDurably(mapOf("b" to "second")))
        assertEquals(mapOf("a" to "first", "b" to "second"), subject.readAll())
        assertTrue(subject.replaceAllDurably(mapOf("c" to "third")))
        assertEquals(mapOf("c" to "third"), subject.readAll())
        assertEquals(3, provider.uses)
        assertEquals(mapOf("c" to "third"), store().readAll())
    }

    @Test
    fun cachedWriteMatchesAFreshOpenForTextThatDoesNotSurviveEncoding() {
        val subject = cachingStore(TestCountingKeyProvider(key))
        subject.write("a", "lone\uD83D surrogate")
        assertEquals(store().readAll(), subject.readAll())
    }

    @Test
    fun cachedMapCannotBeModifiedByACaller() {
        store().write("a", "first")
        store().write("b", "second")
        val subject = cachingStore(TestCountingKeyProvider(key))
        assertThrows(UnsupportedOperationException::class.java) {
            @Suppress("UNCHECKED_CAST")
            (subject.readAll() as MutableMap<String, String>)["a"] = "changed"
        }
        assertEquals(mapOf("a" to "first", "b" to "second"), subject.readAll())
    }

    @Test
    fun cachedPayloadIsNotServedToAnotherKey() {
        store().write("a", "first")
        cachingStore(TestCountingKeyProvider(key)).readAll()
        assertThrows(GeneralSecurityException::class.java) {
            cachingStore(TestCountingKeyProvider(testAesKey())).readAll()
        }
    }

    @Test
    fun storeWithTheCacheOffDoesNotFillTheSharedCache() {
        val provider = TestCountingKeyProvider(key)
        val plain = KeystoreSecureStore(context, FILE, provider)
        plain.write("a", "secret")
        plain.readAll()
        val usesBefore = provider.uses
        assertEquals(mapOf("a" to "secret"), cachingStore(provider).readAll())
        assertEquals(usesBefore + 1, provider.uses)
    }

    @Test
    fun storeWithTheCacheOffIsNotServedFromTheSharedCache() {
        val provider = TestCountingKeyProvider(key)
        cachingStore(provider).write("a", "secret")
        val usesBefore = provider.uses
        KeystoreSecureStore(context, FILE, provider).readAll()
        assertEquals(usesBefore + 1, provider.uses)
    }

    private fun assertClearsEvictCache(
        provider: TestCountingKeyProvider,
        writer: KeystoreSecureStore,
        reader: KeystoreSecureStore,
        value: String,
        clears: List<() -> Unit>,
        removeBeforeClear: Boolean = false,
    ) {
        for (clear in clears) {
            writer.write("a", value)
            val sealed = prefs().getString("payload", null)
            if (removeBeforeClear) {
                prefs().edit().remove("payload").commit()
            } else {
                assertEquals(mapOf("a" to value), reader.readAll())
            }
            clear()
            prefs().edit().putString("payload", sealed).commit()
            val usesBefore = provider.uses
            assertEquals(mapOf("a" to value), reader.readAll())
            assertEquals(usesBefore + 1, provider.uses)
        }
    }

    @Test
    fun clearingDropsTheCachedPayload() {
        val provider = TestCountingKeyProvider(key)
        val subject = cachingStore(provider)
        val clears = listOf<() -> Unit>({ subject.clear() }, { subject.clearDurably() }, { subject.readAll() })
        assertClearsEvictCache(provider, subject, subject, "first", clears, removeBeforeClear = true)
    }

    @Test
    fun rejectedPayloadIsNotCached() {
        val subject = cachingStore(TestCountingKeyProvider(key))
        subject.write("a", "first")
        flipPayloadByte(-1)
        assertThrows(GeneralSecurityException::class.java) { subject.readAll() }
        assertThrows(GeneralSecurityException::class.java) { subject.readAll() }
    }

    @Test
    fun freshReadOpensACachedPayloadAgain() {
        store().write("a", "first")
        val provider = TestCountingKeyProvider(key)
        val subject = cachingStore(provider)
        subject.readAll()
        assertEquals(mapOf("a" to "first"), subject.readAll(fresh = true))
        assertEquals(mapOf("a" to "first"), subject.readAll())
        assertEquals(2, provider.uses)
    }

    @Test
    fun nonCachingClearEvictsSharedStaticCache() {
        val provider = TestCountingKeyProvider(key)
        val caching = cachingStore(provider)
        val plain = KeystoreSecureStore(context, FILE, provider, cacheReads = false)
        val clears = listOf<() -> Unit>({ plain.clear() }, { plain.clearDurably() })
        assertClearsEvictCache(provider, caching, caching, "secret", clears)
    }

    private companion object {
        const val FILE = "test.keystore.store"
        const val IV_BYTES = 12
    }
}
