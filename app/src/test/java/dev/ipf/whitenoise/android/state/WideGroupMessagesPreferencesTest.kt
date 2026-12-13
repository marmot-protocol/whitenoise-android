package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.core.GroupProjector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Persistence, override resolution, account isolation, cleanup and projector contracts for Wide group messages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WideGroupMessagesPreferencesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val preferences by lazy { context.getSharedPreferences("whitenoise", Context.MODE_PRIVATE) }

    /** Starts every test from empty preferences. */
    @Before
    fun clearPreferences() {
        preferences.edit().clear().commit()
    }

    /** The global default starts Off and survives a new state instance. */
    @Test
    fun globalDefaultStartsOffAndPersistsAcrossInstances() {
        val registry = ScopedCacheRegistry()
        val first = WideGroupMessagesState(registry, preferences, maxEntries = 32)
        assertFalse(first.globalDefaultEnabled)
        assertFalse(first.isWideGroupMessages("account-a", "group-1"))

        first.updateGlobalDefault(true)
        assertTrue(first.globalDefaultEnabled)
        assertTrue(first.isWideGroupMessages("account-a", "group-1"))

        val second = WideGroupMessagesState(ScopedCacheRegistry(), preferences, maxEntries = 32)
        assertTrue(second.globalDefaultEnabled)
        assertTrue(second.isWideGroupMessages("account-a", "group-1"))
    }

    /** A group override wins over the global default either way, and clearing it inherits again. */
    @Test
    fun perGroupOverrideBeatsGlobalInBothDirectionsAndInheritsWhenCleared() {
        val state = WideGroupMessagesState(ScopedCacheRegistry(), preferences, maxEntries = 32)
        assertFalse(state.isWideGroupMessages("account-a", "GROUP-1"))

        // Global Off, per-group On -> wide for group-1 only.
        state.updateOverride("account-a", "GROUP-1", WideGroupMessagesOverride.ON)
        assertEquals(WideGroupMessagesOverride.ON, state.overrideFor("account-a", "group-1"))
        assertTrue(state.isWideGroupMessages("account-a", "group-1"))
        assertFalse(state.isWideGroupMessages("account-a", "group-2"))

        // Global On, per-group Off -> standard for group-2 while group-3 inherits On.
        state.updateGlobalDefault(true)
        state.updateOverride("account-a", "group-2", WideGroupMessagesOverride.OFF)
        assertFalse(state.isWideGroupMessages("account-a", "group-2"))
        assertTrue(state.isWideGroupMessages("account-a", "group-3"))

        // Clearing override restores inheritance from current global default.
        state.updateOverride("account-a", "group-2", null)
        assertNull(state.overrideFor("account-a", "group-2"))
        assertTrue(state.isWideGroupMessages("account-a", "group-2"))

        // Reloading from SharedPreferences preserves all stored overrides.
        val reloaded = WideGroupMessagesState(ScopedCacheRegistry(), preferences, maxEntries = 32)
        assertEquals(WideGroupMessagesOverride.ON, reloaded.overrideFor("account-a", "group-1"))
        assertNull(reloaded.overrideFor("account-a", "group-2"))
    }

    /** Overrides are kept per account and their keys are removed with the account. */
    @Test
    fun overridesAreAccountScopedAndMatchedForAccountCleanup() {
        val state = WideGroupMessagesState(ScopedCacheRegistry(), preferences, maxEntries = 32)
        state.updateGlobalDefault(true)
        state.updateOverride("account-a", "group-1", WideGroupMessagesOverride.OFF)
        state.updateOverride("account-b", "group-1", WideGroupMessagesOverride.ON)

        assertFalse(state.isWideGroupMessages("account-a", "group-1"))
        assertTrue(state.isWideGroupMessages("account-b", "group-1"))

        val keyA = requireNotNull(WideGroupMessagesPreferences.chatKey("account-a", "group-1"))
        val keyB = requireNotNull(WideGroupMessagesPreferences.chatKey("account-b", "group-1"))
        val departingA = AccountResidueMatch.departing(label = "account-a", accountId = null)

        assertTrue(mainPreferenceAccountKey(keyA, departingA))
        assertFalse(mainPreferenceAccountKey(keyB, departingA))
        assertFalse(mainPreferenceAccountKey(WideGroupMessagesPreferences.KEY_GLOBAL_DEFAULT, departingA))
    }

    /** Wide group mode hides sender avatars but keeps sender names. */
    @Test
    fun projectorHidesAvatarsWhileKeepingSenderNamesInWideGroupMode() {
        assertTrue(GroupProjector.shouldShowTranscriptSenderAvatar(isDm = false, mine = false))
        assertFalse(
            GroupProjector.shouldShowTranscriptSenderAvatar(
                isDm = false,
                mine = false,
                hideSenderAvatars = true,
            ),
        )

        val standardSingle =
            GroupProjector.transcriptSenderDecoration(
                isDm = false,
                mine = false,
                sameSenderAsOlderBubble = false,
                sameSenderAsNewerBubble = false,
                hideSenderAvatars = false,
            )
        assertTrue(standardSingle.showName)
        assertTrue(standardSingle.showAvatar)

        val wideStart =
            GroupProjector.transcriptSenderDecoration(
                isDm = false,
                mine = false,
                sameSenderAsOlderBubble = false,
                sameSenderAsNewerBubble = false,
                hideSenderAvatars = true,
            )
        assertTrue(wideStart.showName)
        assertFalse(wideStart.showAvatar)

        val wideContinuation =
            GroupProjector.transcriptSenderDecoration(
                isDm = false,
                mine = false,
                sameSenderAsOlderBubble = true,
                sameSenderAsNewerBubble = false,
                hideSenderAvatars = true,
            )
        assertFalse(wideContinuation.showName)
        assertFalse(wideContinuation.showAvatar)

        val dm =
            GroupProjector.transcriptSenderDecoration(
                isDm = true,
                mine = false,
                sameSenderAsOlderBubble = false,
                sameSenderAsNewerBubble = false,
                hideSenderAvatars = true,
            )
        assertFalse(dm.showName)
        assertFalse(dm.showAvatar)
    }
}
