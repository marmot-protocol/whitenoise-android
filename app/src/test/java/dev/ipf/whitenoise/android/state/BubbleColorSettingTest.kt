package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.share.PrivateShareFiles
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Codec, device, account and chat resolution, legacy import and cleanup for chat bubble colours. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BubbleColorSettingTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences by lazy { context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE) }

    /** Starts every test from empty preferences. */
    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    /** Partial pairs round-trip; a malformed, translucent or repeated theme makes the whole value unreadable. */
    @Test
    fun codecRoundTripsAndRejectsMalformedValues() {
        val colors =
            BubbleColors.THEME
                .with(BubbleTheme.Light, BubbleColorPair(RED, null))
                .with(BubbleTheme.Amoled, BubbleColorPair(null, BLUE))

        assertEquals("light:ffaa0000:-;amoled:-:ff0000aa", BubbleColorsCodec.encode(colors))
        assertEquals(colors, BubbleColorsCodec.decode(BubbleColorsCodec.encode(colors)))
        assertEquals(BubbleColors.THEME, BubbleColorsCodec.decode(""))
        listOf("light:ffaa0000", "light:00aa0000:-", "light:-:-;light:-:-", "sepia:-:-", "light:ffaa000:-")
            .forEach { assertNull(it, BubbleColorsCodec.decode(it)) }
    }

    /** Setting one theme's pair keeps the other themes; an empty pair drops its theme. */
    @Test
    fun withReplacesOnlyOneTheme() {
        val colors = BubbleColors.THEME.with(BubbleTheme.Dark, BubbleColorPair(RED, BLUE))

        val light = colors.with(BubbleTheme.Light, BubbleColorPair(BLUE, null))

        assertEquals(BubbleColorPair(RED, BLUE), light.pair(BubbleTheme.Dark))
        assertEquals(BubbleColorPair(BLUE, null), light.pair(BubbleTheme.Light))
        assertEquals(colors, light.with(BubbleTheme.Light, BubbleColors.NO_COLORS))
    }

    /** Chat, then account, then device decides, and only the active theme's colour of a side applies. */
    @Test
    fun chatThenAccountThenDeviceDecides() {
        val state = appState()
        assertNull(state.bubbleColorArgb(BubbleTheme.Light, BubbleSide.Mine, GROUP, "account-a"))

        state.save(SettingScope.Device, light(RED))
        assertEquals(RED, state.bubbleColorArgb(BubbleTheme.Light, BubbleSide.Mine, GROUP, "account-b"))
        assertNull(state.bubbleColorArgb(BubbleTheme.Dark, BubbleSide.Mine, GROUP, "account-b"))

        state.save(SettingScope.Account(OWNER_A), light(BLUE))
        assertEquals(BubbleColorPair(BLUE, null), state.defaultBubbleColors(BubbleTheme.Light))
        assertEquals(RED, state.bubbleColorArgb(BubbleTheme.Light, BubbleSide.Mine, GROUP, "account-b"))

        state.save(SettingScope.Chat(OWNER_A, GROUP), light(GREEN))
        val reloaded = appState()
        assertEquals(GREEN, reloaded.bubbleColorArgb(BubbleTheme.Light, BubbleSide.Mine, GROUP, "account-a"))
        assertEquals(BLUE, reloaded.bubbleColorArgb(BubbleTheme.Light, BubbleSide.Mine, "group-2", "account-a"))
        assertEquals(SettingSource.Device, reloaded.bubbleColorsForDevice().source)
    }

    /**
     * The device colours import to the device and an account's to the account, with each slot the account left unset
     * taken from the device. A chat's colours applied in every theme, and a side it left unset followed the account,
     * so its pair is copied into each theme over the account's.
     */
    @Test
    fun legacyColorsImportPerLevel() =
        runBlocking {
            preferences
                .edit()
                .putLong("${LegacyBubbleColors.GLOBAL_PREFIX}light:mine", RED)
                .putLong("${LegacyBubbleColors.GLOBAL_PREFIX}account-a:dark:other", BLUE)
                .putLong(chatKey("account-a", "mine"), GREEN)
                .commit()
            val state = appState()

            state.migrateScopedSettings().getOrThrow()

            assertEquals(emptyMap<String, Any?>(), preferences.all.filterKeys { it.startsWith("bubble_color_") })
            assertEquals(RED, state.bubbleColorArgb(BubbleTheme.Light, BubbleSide.Mine, GROUP, "account-b"))
            // The account keeps the device's Light colour in the slot it left unset, as older versions copied it.
            assertEquals(RED, state.bubbleColorArgb(BubbleTheme.Light, BubbleSide.Mine, "group-2", "account-a"))
            assertNull(state.bubbleColorArgb(BubbleTheme.Dark, BubbleSide.Mine, "group-2", "account-a"))
            assertEquals(BLUE, state.bubbleColorArgb(BubbleTheme.Dark, BubbleSide.Other, "group-2", "account-a"))
            BubbleTheme.entries.forEach { theme ->
                assertEquals(GREEN, state.bubbleColorArgb(theme, BubbleSide.Mine, GROUP, "account-a"))
            }
            assertEquals(BLUE, state.bubbleColorArgb(BubbleTheme.Dark, BubbleSide.Other, GROUP, "account-a"))
            assertNull(state.bubbleColorArgb(BubbleTheme.Light, BubbleSide.Other, GROUP, "account-a"))
        }

    /** A chat with no account colours of its own fills its unset side from the device's colours. */
    @Test
    fun legacyChatSideFallsBackToTheDevice() {
        val device = ScopedPreferenceKey.encode(SettingScope.Device, ID)!!
        val legacyDevice = "${LegacyBubbleColors.GLOBAL_PREFIX}dark:other"
        val chat = chatKey("account-a", "mine")
        val views =
            listOf(
                ScopedSettingsView(mapOf(device to "dark:-:ffaa0000"), mapOf(chat to GREEN)),
                ScopedSettingsView(emptyMap(), mapOf(legacyDevice to RED, chat to GREEN)),
            )
        val padded = SettingOwner(" account-a ", "a2")
        val expected =
            BubbleTheme.entries.fold(BubbleColors.THEME) { colors, theme ->
                colors.with(theme, BubbleColorPair(GREEN, if (theme == BubbleTheme.Dark) RED else null))
            }
        val claimants = listOf(OWNER_A, padded)

        for (view in views) {
            val imported = view.ownerImport(LegacyBubbleColors.migration, padded, claimants)
            assertEquals(setOf(chat), imported.retire)
            claimants.forEach { owner ->
                val key = ScopedPreferenceKey.encode(SettingScope.Chat(owner, GROUP), ID)
                assertEquals(BubbleColorsCodec.encode(expected), imported.values[key])
            }
        }
    }

    /** Wiping one label preserves its twin's legacy bubble pair before either account imports it. */
    @Test
    fun wipePreservesUnimportedColorsForAnAccountWithTheSameTrimmedLabel() =
        runBlocking {
            val padded = SettingOwner(" account-a ", "a2")
            val device = "${LegacyBubbleColors.GLOBAL_PREFIX}dark:other"
            val legacyChat = chatKey("account-a", "mine")
            preferences
                .edit()
                .putLong(device, RED)
                .putLong(legacyChat, GREEN)
                .commit()
            val accounts = listOf(OWNER_A, padded).map { UiOtherFixtures.account(it.label, it.accountIdHex) }
            val state = appState(accounts)
            val survivor = SettingScope.Chat(OWNER_A, GROUP)
            val wiped = SettingScope.Chat(padded, GROUP)

            val cleanup = AccountWipeCleanup(padded.label, shareAccount = null, removed = true)
            assertTrue(state.accountWipeCleanupJournal().record(cleanup))
            assertTrue(state.finishAccountWipeCleanup(cleanup, PrivateShareFiles(context)))

            val saved = state.scopedSettings.explicit(BUBBLE_COLORS_SETTING, survivor)
            assertEquals(BubbleColorPair(GREEN, RED), saved?.pair(BubbleTheme.Dark))
            assertFalse(preferences.contains(legacyChat))
            assertTrue(preferences.contains(device))
            state.migrateScopedSettings().getOrThrow()
            assertNull(state.scopedSettings.explicit(BUBBLE_COLORS_SETTING, wiped))
        }

    /** Chat removal retires the legacy chat colours in its own commit, so a later import cannot restore them. */
    @Test
    fun chatRemovalRetiresLegacyColors() =
        runBlocking {
            preferences.edit().putLong(chatKey("account-a", "mine"), GREEN).commit()
            val state = appState()

            state.removeChatSettings("account-a", "GROUP-1").getOrThrow()
            state.migrateScopedSettings().getOrThrow()

            assertFalse(preferences.contains(chatKey("account-a", "mine")))
            assertNull(state.bubbleColorArgb(BubbleTheme.Light, BubbleSide.Mine, GROUP, "account-a"))
        }

    /** Legacy account and chat keys left behind by an unresolved import still go with their account. */
    @Test
    fun legacyKeysAreMatchedForAccountCleanup() {
        val departingA = AccountResidueMatch.departing(label = "account-a", accountId = null)

        assertTrue(mainPreferenceAccountKey(chatKey("account-a", "mine"), departingA))
        assertTrue(mainPreferenceAccountKey("${LegacyBubbleColors.GLOBAL_PREFIX}account-a:dark:other", departingA))
        assertFalse(mainPreferenceAccountKey(chatKey("account-b", "mine"), departingA))
        assertTrue(isScopedLegacyKey(chatKey("account:a", "mine")))
        assertTrue(isScopedLegacyKey("${LegacyBubbleColors.GLOBAL_PREFIX}account-a:dark:other"))
        assertFalse(isScopedLegacyKey("${LegacyBubbleColors.GLOBAL_PREFIX}dark:other"))
    }

    /** Overrides the sent bubble colour only in Light. */
    private fun light(mine: Long) = BubbleColors.THEME.with(BubbleTheme.Light, BubbleColorPair(mine, null))

    /** Legacy key for [account]'s [side] in the shared fixture chat. */
    private fun chatKey(
        account: String,
        side: String,
    ) = "${LegacyBubbleColors.CHAT_PREFIX}$account:$GROUP:$side"

    /** Two account bindings share the test chat and observe their own scoped preferences. */
    private fun appState(
        accounts: List<AccountSummaryFfi> =
            listOf(UiOtherFixtures.account("account-a", "aa"), UiOtherFixtures.account("account-b", "bb")),
    ) = WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore(UiOtherFixtures.NoDrafts),
        accountIdHexResolver = { if (it == "account-b") "bb" else "aa" },
        accounts = accounts,
        activeAccountRef = "account-a",
        profileReader = { null },
    )

    /** Uses the same commit path as a real edit, with no pending UI work on Main. */
    private fun WhiteNoiseAppState.save(
        scope: SettingScope,
        value: BubbleColors,
    ) = runBlocking { saveSetting(BUBBLE_COLORS_SETTING, scope, value).getOrThrow() }

    private companion object {
        const val GROUP = "group-1"
        const val ID = "bubble_colors"
        const val RED = 0xFFAA0000L
        const val GREEN = 0xFF00AA00L
        const val BLUE = 0xFF0000AAL
        val OWNER_A = SettingOwner("account-a", "aa")
    }
}
