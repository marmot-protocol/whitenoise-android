package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Behaviour contract of Share & connect: back, share, copy and the scanner entry each reach their caller. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class ShareConnectScreenBehaviorTest {
    @get:Rule
    val composeRule = createComposeRule()
    private var backCount = 0
    private var urlShareCount = 0
    private var pictureShareCount = 0
    private var copyCount = 0
    private var scannerCount = 0
    private var saveCount = 0
    private var searchTarget: String? = null
    private val savingState = mutableStateOf(false)
    private val sharingState = mutableStateOf(false)

    /** Restores the platform font scale that the large-text case raises. */
    @After
    fun restorePlatformFontScale() {
        RuntimeEnvironment.setFontScale(1f)
    }

    /** Back and both explicit top-bar share choices invoke their callers once per tap. */
    @Test fun backAndShareFireOncePerTap() {
        mount()
        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.onNodeWithTag("share_connect.share").performClick()
        composeRule.onNodeWithText("Share profile URL").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("share_connect.share").performClick()
        composeRule.onNodeWithText("Share profile card").assertIsDisplayed().performClick()
        composeRule.runOnIdle {
            assertEquals(1, backCount)
            assertEquals(1, urlShareCount)
            assertEquals(1, pictureShareCount)
        }
    }

    /** The key capsule is one 48 dp button that copies and reports its copied state. */
    @Test fun keyCapsuleCopiesAndAnnouncesTheCopiedState() {
        mount(copied = false)
        composeRule
            .onNodeWithTag("share_connect.copy_public_key")
            .performScrollTo()
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Not copied"))
            .performClick()
        composeRule.runOnIdle { assertEquals(1, copyCount) }
    }

    /** While copied, the capsule announces its copied state. */
    @Test fun copiedCapsuleShowsTheCopiedDescription() {
        mount(copied = true)
        composeRule
            .onNodeWithTag("share_connect.copy_public_key")
            .performScrollTo()
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Copied"))
    }

    /** The scanner entry and invalid-scan warning are both visible without scrolling. */
    @Test fun scanButtonOpensTheScannerAndInvalidScansExplain() {
        mount(scanInvalid = true)
        composeRule.onNodeWithText("Scan QR code").assertIsDisplayed().performClick()
        composeRule.onNode(hasText("That QR code doesn’t contain a White Noise profile.")).assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(1, scannerCount) }
    }

    /** The visible address and the text that TalkBack reads omit the root marker. */
    @Test fun identityColumnShowsJustTheRootDomain() {
        mount(address = "_@example.com")
        composeRule.onNodeWithText("example.com").assertIsDisplayed()
        composeRule.onNodeWithText("_@example.com").assertDoesNotExist()
    }

    @Test fun identityColumnShowsNameAddressAndCaption() {
        mount()
        composeRule.onNodeWithText("Alice").assertIsDisplayed()
        composeRule.onNodeWithText("alice@example.com").assertIsDisplayed()
        composeRule.onNodeWithText("Scan to connect.").performScrollTo().assertIsDisplayed()
    }

    /** The screen shows one key: short until tapped, then copied and expanded in groups of five (#3321). */
    @Test fun tappingTheShortKeyCopiesAndExpandsTheWholeKey() {
        mount()
        val npub = shareConnectFixture.npub
        val text = composeRule.onNodeWithTag("share_connect.full_public_key", useUnmergedTree = true)
        text.performScrollTo().assertIsDisplayed().assertTextEquals(publicKeyShortForm(npub))
        composeRule
            .onNodeWithTag("share_connect.copy_public_key")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Text, listOf(AnnotatedString(npub))))
            .performClick()
        composeRule.runOnIdle { assertEquals(1, copyCount) }
        text.assertTextEquals(publicKeyDisplayGroups(npub).joinToString(" "))
        composeRule.onAllNodesWithText(npub, substring = true).assertCountEquals(1)
    }

    /** Save to gallery is the Share menu's last entry, and the toolbar carries no separate save action. */
    @Test fun saveToGalleryLivesOnlyInsideTheShareMenu() {
        mount()
        composeRule.onNodeWithTag(SAVE_ENTRY).assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Save").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Download").assertDoesNotExist()
        openShareMenu()
        composeRule.onNodeWithText("Share profile URL").assertIsDisplayed()
        composeRule.onNodeWithText("Share profile card").assertIsDisplayed()
        composeRule.onNodeWithTag(SAVE_ENTRY).assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText("Save to gallery").assertIsDisplayed()
    }

    /** One tap on Save to gallery closes the menu and reaches only the save caller. */
    @Test fun saveToGalleryClosesTheMenuAndFiresOncePerTap() {
        mount()
        openShareMenu()
        composeRule.onNodeWithTag(SAVE_ENTRY).performClick()
        composeRule.onNodeWithText("Save to gallery").assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(1, saveCount)
            assertEquals(0, pictureShareCount)
            assertEquals(0, urlShareCount)
        }
    }

    /** A saving export disables Share, announces Saving, keeps the menu shut and leaves the scanner usable. */
    @Test fun savingDisablesShareAnnouncesSavingAndPreservesScanner() {
        mount(saving = true)
        val trigger = composeRule.onNodeWithTag("share_connect.share").assertIsNotEnabled()
        val config = trigger.fetchSemanticsNode().config
        assertEquals("Saving…", config[SemanticsProperties.StateDescription])
        assertEquals(listOf("Share profile"), config[SemanticsProperties.ContentDescription])
        trigger.performClick()
        composeRule.onNodeWithText("Save to gallery").assertDoesNotExist()
        composeRule.onNodeWithText("Scan QR code").performClick()
        composeRule.runOnIdle {
            assertEquals(1, scannerCount)
            assertEquals(0, saveCount)
        }
    }

    /** A picture share in flight also disables the trigger, without claiming that a save is running. */
    @Test fun pictureSharingDisablesShareWithoutASavingAnnouncement() {
        sharingState.value = true
        mount()
        val trigger = composeRule.onNodeWithTag("share_connect.share").assertIsNotEnabled()
        val config = trigger.fetchSemanticsNode().config
        assertFalse(config.contains(SemanticsProperties.StateDescription))
        assertEquals(listOf("Share profile"), config[SemanticsProperties.ContentDescription])
    }

    /** A nonblank display value without a parsed profile link keeps the entry visible but disabled. */
    @Test fun invalidProfileDisablesTheSaveEntry() {
        mount(canSave = false)
        openShareMenu()
        composeRule
            .onNodeWithTag(SAVE_ENTRY)
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .performClick()
        composeRule.onNodeWithText("Share profile URL").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(0, saveCount) }
    }

    /** A save that starts behind an open menu, as a captured accessibility action could, closes it for good. */
    @Test fun exportStartedWhileTheMenuIsOpenClosesItAndItStaysClosed() {
        mount()
        openShareMenu()
        composeRule.runOnIdle { savingState.value = true }
        composeRule.onNodeWithText("Save to gallery").assertDoesNotExist()
        composeRule.onNodeWithTag("share_connect.share").assertIsNotEnabled()
        composeRule.runOnIdle { savingState.value = false }
        composeRule.onNodeWithTag("share_connect.share").assertIsEnabled()
        composeRule.onNodeWithText("Save to gallery").assertDoesNotExist()
    }

    /** At 200% text in RTL the Save to gallery entry stays visible, enabled and activatable. */
    @Test fun saveToGalleryStaysReachableAtLargeTextInRtl() {
        // The popup window reads the platform font scale, not the composition's density override, so set both.
        RuntimeEnvironment.setFontScale(2f)
        mount(largeTextRtl = true)
        openShareMenu()
        composeRule.onNodeWithText("Save to gallery").assertIsDisplayed()
        composeRule.onNodeWithTag(SAVE_ENTRY).assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(1, saveCount) }
    }

    /** Opens the Share menu from its top-bar trigger. */
    private fun openShareMenu() {
        composeRule.onNodeWithTag("share_connect.share").performClick()
    }

    /** Search reveals the existing pinned scanner control without opening the scanner. */
    @Test fun scannerSearchRevealDoesNotInvokeUntilExplicitTap() {
        searchTarget = "ShareConnect.scan_qr_code"
        composeRule.mainClock.autoAdvance = false
        mount()
        assertTargetRevealed("share_connect.open_scanner")
        composeRule.runOnIdle { assertEquals(0, scannerCount) }
        composeRule.onNodeWithTag("share_connect.open_scanner").performClick()
        composeRule.runOnIdle { assertEquals(1, scannerCount) }
    }

    /** A toolbar reveal must not expand its menu or export anything. */
    @Test fun shareSearchRevealPreservesClosedMenuAndCallbacks() {
        searchTarget = "ShareConnect.share"
        composeRule.mainClock.autoAdvance = false
        mount()
        assertTargetRevealed("share_connect.share")
        composeRule.onNodeWithTag(SAVE_ENTRY).assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(0, urlShareCount)
            assertEquals(0, pictureShareCount)
            assertEquals(0, saveCount)
        }
        composeRule.onNodeWithTag("share_connect.share").performClick()
        composeRule.onNodeWithTag(SAVE_ENTRY).assertIsDisplayed()
    }

    /** The key retains its explicit-copy action under a reveal wrapper. */
    @Test fun copySearchRevealDoesNotCopyUntilExplicitTap() {
        searchTarget = "ShareConnect.copy_public_key"
        composeRule.mainClock.autoAdvance = false
        mount()
        assertTargetRevealed("share_connect.copy_public_key")
        composeRule.runOnIdle { assertEquals(0, copyCount) }
        composeRule.onNodeWithTag("share_connect.copy_public_key").performClick()
        composeRule.runOnIdle { assertEquals(1, copyCount) }
    }

    /** Verifies the actual widget is inside its resource-labelled reveal before the highlight expires. */
    private fun assertTargetRevealed(tag: String) {
        composeRule.mainClock.advanceTimeBy(32)
        val context =
            androidx.test.core.app.ApplicationProvider
                .getApplicationContext<android.content.Context>()
        val target = settingsSearchCatalog().single { it.id == searchTarget }
        val description = context.getString(R.string.settings_search_revealed, context.getString(target.titleRes))
        val revealed = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, description)
        composeRule
            .onNodeWithTag(tag, useUnmergedTree = true)
            .assertIsDisplayed()
            .assert(revealed or hasAnyAncestor(revealed))
        composeRule.mainClock.autoAdvance = true
    }

    /** Mounts the composable under test. */
    private fun mount(
        address: String = shareConnectFixture.nostrAddress,
        copied: Boolean = false,
        scanInvalid: Boolean = false,
        saving: Boolean = false,
        canSave: Boolean = true,
        largeTextRtl: Boolean = false,
    ) {
        savingState.value = saving
        composeRule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalSettingsSearchTarget provides settingsSearchCatalog().find { it.id == searchTarget },
                LocalDensity provides Density(density.density, if (largeTextRtl) 2f else 1f),
                LocalLayoutDirection provides if (largeTextRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = false) {
                    ShareConnectContent(
                        profile = shareConnectFixture.copy(nostrAddress = address),
                        qrContent = "marmot://profile/${shareConnectFixture.npub}?from=qr",
                        copied = copied,
                        scanInvalid = scanInvalid,
                        pictureShareInProgress = sharingState.value,
                        gallerySaveInProgress = savingState.value,
                        canSaveToGallery = canSave,
                        onSaveToGallery = { saveCount++ },
                        onBack = { backCount++ },
                        onShareUrl = { urlShareCount++ },
                        onSharePicture = { pictureShareCount++ },
                        onCopy = { copyCount++ },
                        onOpenScanner = { scannerCount++ },
                    )
                }
            }
        }
    }

    private companion object {
        const val SAVE_ENTRY = "share_connect.save_to_gallery"
    }
}

/** Alice with a verified-looking address and a complete, checksum-valid npub, so her key can be copied. */
internal val shareConnectFixture =
    ShareConnectProfile(
        name = "Alice",
        npub = "npub1qqqqqqqqqqqqqqqqqqqqqppppppppqqqqqqqqqqqqqqqqqqqqqqqkrvh2t",
        seed = "alice-account-id",
        pictureUrl = null,
        nostrAddress = "alice@example.com",
    )
