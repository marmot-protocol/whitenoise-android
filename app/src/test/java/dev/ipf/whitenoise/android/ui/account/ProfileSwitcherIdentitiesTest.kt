package dev.ipf.whitenoise.android.ui.account

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.AccountSwitchProfileSeed
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The open switcher keeps its rows readable while an account switch empties the caches behind them. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProfileSwitcherIdentitiesTest {
    @get:Rule val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Application>()

    /** Local reads never answer, so a cleared cache stays empty for as long as the test looks at it. */
    private val app =
        WhiteNoiseAppState(
            context,
            DraftStore.forContext(context),
            { null },
            listOf(ACTIVE, PUBLISHED, GENERATED),
            ACTIVE.label,
            profileReader = { awaitCancellation() },
            npubPresentationReader = { awaitCancellation() },
            profileRefreshRequest = {},
        )

    /** The decoded picture lives in a cache of the whole process, so it must not reach another test. */
    @After
    fun dropDecodedPicture() = AvatarImageLoader.clear()

    /** A switch clears the caches under the open sheet, and no row falls back to "Unknown" or to initials. */
    @Test
    fun openSheetKeepsNamesKeysAndPicturesWhenTheSwitchClearsTheCaches() {
        fillCaches()
        val picture = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(PICTURE_COLOR) }
        AvatarImageLoader.putCached(PICTURE, picture.asImageBitmap())
        composeRule.setUiOtherContent {
            AccountSelectorSheet(app, onDismiss = {}, onAddAccount = {}, onAccountSwitched = {})
        }
        assertRow(PUBLISHED.label, "Riley", key('p'))
        assertRow(GENERATED.label, "Humble Salmon", key('q'))
        assertTrue("Riley's row draws the picture", rowDrawsPicture(PUBLISHED.label))

        composeRule.runOnIdle { app.clearCrossAccountCaches(interactiveSwitch = true) }

        assertRow(PUBLISHED.label, "Riley", key('p'))
        assertRow(GENERATED.label, "Humble Salmon", key('q'))
        assertTrue("Riley's row still draws the picture", rowDrawsPicture(PUBLISHED.label))
        composeRule
            .onAllNodesWithText(context.getString(R.string.unknown), useUnmergedTree = true)
            .assertCountEquals(0)
    }

    /** A name loaded after the switch replaces the remembered one. */
    @Test
    fun openSheetShowsAProfileThatChangedOnceItIsLoadedAgain() {
        fillCaches()
        composeRule.setUiOtherContent {
            AccountSelectorSheet(app, onDismiss = {}, onAddAccount = {}, onAccountSwitched = {})
        }
        composeRule.runOnIdle {
            app.clearCrossAccountCaches(interactiveSwitch = true)
            app.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(PUBLISHED.accountIdHex, null, "Morgan", null))
        }

        assertRow(PUBLISHED.label, "Morgan", key('p'))
    }

    /** A remembered picture fills an empty cache, but not a loaded profile that has no picture. */
    @Test
    fun removedPictureIsNotBroughtBackByTheRememberedOne() {
        fillCaches()
        val identities = ProfileSwitcherIdentities(app.profiles)
        val id = PUBLISHED.accountIdHex
        composeRule.runOnIdle {
            assertEquals(PICTURE, identities.avatarUrl(id))
            app.clearCrossAccountCaches(interactiveSwitch = true)
            assertEquals(PICTURE, identities.avatarUrl(id))
            app.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(id, null, "Riley", null))
            assertNull(identities.avatarUrl(id))
        }
    }

    /** Two profiles with a published name, one of them with a picture, and one that only has its generated name. */
    private fun fillCaches() {
        val profiles = app.profiles
        app.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(ACTIVE.accountIdHex, null, "Alice", null))
        app.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(PUBLISHED.accountIdHex, null, "Riley", PICTURE))
        app.applyAccountSwitchProfileSeed(AccountSwitchProfileSeed(GENERATED.accountIdHex, null, null, null))
        profiles.defaultPseudonyms.putIfCurrent(GENERATED.accountIdHex, "Humble Salmon") { true }
        profiles.npubs.put(ACTIVE.accountIdHex, npub('z'))
        profiles.npubs.put(PUBLISHED.accountIdHex, npub('p'))
        profiles.npubs.put(GENERATED.accountIdHex, npub('q'))
    }

    /** The row of [label] shows both its name and its shortened key. */
    private fun assertRow(
        label: String,
        name: String,
        key: String,
    ) {
        val row = hasAnyAncestor(hasTestTag("profile_switcher.profile.$label"))
        composeRule.onNode(row and hasText(name), useUnmergedTree = true).assertExists()
        composeRule.onNode(row and hasText(key), useUnmergedTree = true).assertExists()
    }

    /** Whether the row of [label] draws the color that only the decoded picture has. */
    private fun rowDrawsPicture(label: String): Boolean {
        val row = composeRule.onNodeWithTag("profile_switcher.profile.$label", useUnmergedTree = true)
        val bitmap = row.captureToImage().asAndroidBitmap()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return PICTURE_COLOR in pixels
    }

    private companion object {
        const val PICTURE = "https://example.com/riley.png"
        const val PICTURE_COLOR = Color.MAGENTA

        // Labels are public keys, as MDK assigns them, so no local label can stand in for a missing name.
        val ACTIVE = "aa".repeat(32).let { UiOtherFixtures.account(it, it) }
        val PUBLISHED = "bb".repeat(32).let { UiOtherFixtures.account(it, it) }
        val GENERATED = "cc".repeat(32).let { UiOtherFixtures.account(it, it) }

        /** A full-length npub made of one repeated character. */
        fun npub(fill: Char) = "npub1" + fill.toString().repeat(58)

        /** The shortened key a row shows for [npub]. */
        fun key(fill: Char) = IdentityFormatter.short(npub(fill), prefix = 10, suffix = 8)
    }
}
