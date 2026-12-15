package dev.ipf.whitenoise.android.translation

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** The composer's per-chat outgoing language, the provider notice and the one-time pre-notice reset. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TranslationPreferencesTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val stored get() = context.getSharedPreferences(TRANSLATION_PREFERENCES_NAME, 0)

    @Before fun reset() {
        stored.edit().clear().commit()
    }

    /** The outgoing language is scoped to one account and chat and stored exactly as the engine spells it. */
    @Test fun outgoingLanguageStaysWithItsChat() {
        val preferences = TranslationPreferences(context)
        assertNull(preferences.outgoingTarget("a", "group"))
        preferences.setOutgoingTarget("a", "group", "zh_hant")
        assertEquals("zh_hant", TranslationPreferences(context).outgoingTarget("a", "group"))
        assertNull(preferences.outgoingTarget("b", "group"))
        assertNull(preferences.outgoingTarget("a", "other"))
        assertEquals("zh_hant", stored.getString("chat:1:a:group:outgoing", null))
    }

    /** Writes accept only catalog targets, and a saved code that left the catalog reads as unchosen. */
    @Test fun outgoingLanguageAcceptsOnlyCatalogTargets() {
        val preferences = TranslationPreferences(context)
        for (code in listOf("zh-Hant", "xx", "nn", "")) {
            assertThrows(IllegalArgumentException::class.java) { preferences.setOutgoingTarget("a", "group", code) }
        }
        stored.edit().putString("chat:1:a:group:outgoing", "xx").commit()
        assertNull(preferences.outgoingTarget("a", "group"))
    }

    /** The provider notice is asked once per install, and only the notice and chosen languages are stored. */
    @Test fun providerNoticeIsRememberedWithoutMessageData() {
        val preferences = TranslationPreferences(context)
        assertFalse(preferences.providerNoticeAccepted())
        assertFalse(isTranslationProviderNoticeAccepted(context))
        preferences.acceptProviderNotice()
        preferences.setOutgoingTarget("account", "group", "de")
        assertTrue(TranslationPreferences(context).providerNoticeAccepted())
        assertTrue(isTranslationProviderNoticeAccepted(context))
        assertEquals(
            setOf("privacy_notice_version", "composer_privacy_notice_version", "chat:7:account:group:outgoing"),
            stored.all.keys,
        )
    }

    /** Pre-notice automatic opt-ins reset once, while languages and Off choices survive for the import. */
    @Test fun legacyAutomaticOptInsResetOnce() {
        stored
            .edit()
            .putBoolean("global", true)
            .putString("target", "es")
            .putString("chat:1:a:group", "ON")
            .putString("chat:1:a:group:target", "fr")
            .putString("chat:1:b:group", "OFF")
            .commit()
        TranslationPreferences(context)
        assertFalse(stored.getBoolean("global", true))
        assertEquals("OFF", stored.getString("chat:1:a:group", null))
        assertEquals("fr", stored.getString("chat:1:a:group:target", null))
        assertEquals("OFF", stored.getString("chat:1:b:group", null))
        assertEquals("es", stored.getString("target", null))

        stored.edit().putString("chat:1:a:group", "ON").commit()
        TranslationPreferences(context)
        assertEquals("ON", stored.getString("chat:1:a:group", null))
    }
}
