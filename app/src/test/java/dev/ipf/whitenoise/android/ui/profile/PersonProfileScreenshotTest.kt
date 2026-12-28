package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.account.StartingAccount
import dev.ipf.whitenoise.android.ui.chats.ChatRowPortFixtures
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalReadyPeople
import dev.ipf.whitenoise.android.ui.common.ReadyPeople
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Profile and shared-group presentation only; fixtures never create identities, follow people or join groups. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class PersonProfileScreenshotTest : ShotsComposeTest() {
    /** The visible root domain keeps its verification check and the original address stays out of semantics. */
    @Test fun verifiedRootAddressShowsDomainAndCheck() {
        profile(name = "root_domain", nip05 = "_@example.com")
        composeRule.onNodeWithText("example.com").assertIsDisplayed()
        composeRule.onNodeWithText("_@example.com").assertDoesNotExist()
        composeRule.onNodeWithContentDescription("Verified Nostr address").assertIsDisplayed()
    }

    @Test fun light() = profile("light")

    @Test fun dark() = profile("dark", dark = true)

    @Test fun amoled() = profile("amoled", dark = true, amoled = true)

    @Test fun unknownFollow() = profile("unknown_follow", follow = ProfileFollowRowState(false, false, false))

    /** Existing native creation busy state remains visible without navigating away. */
    @Test fun busyMessage() = profile("busy_message", busy = true)

    /** AMOLED busy state keeps the dark borderless fill, readable white content/spinner, and no resting divider. */
    @Test fun busyMessageAmoled() = profile("busy_message_amoled", dark = true, amoled = true, busy = true)

    /** A followed person's badge stays whole at the avatar's corner, because the avatar's highlight never clips it. */
    @Test fun followedBadge() = profile("followed", followed = true)

    /** A followed person MDK reports ready carries the Ready to chat icon after the name, apart from the badge. */
    @Test fun readyToChatLight() = profile("ready_light", followed = true, ready = true)

    @Test fun readyToChatAmoled() = profile("ready_amoled", dark = true, amoled = true, followed = true, ready = true)

    @Test
    fun readyToChatLargeRtl() = profile("ready_large_rtl", rtl = true, scale = 1.6f, followed = true, ready = true)

    /** Native self-profile omits contact-only actions. */
    @Test fun self() = profile("self", self = true)

    /** Bounded 520 dp profile content and centered bottom action. */
    @Test
    @Config(qualifiers = "en-w1000dp-h780dp-mdpi")
    fun tablet() = profile("tablet")

    /** RTL and large text in a short adaptive window. */
    @Test
    @Config(qualifiers = "en-w780dp-h360dp-mdpi")
    fun shortLargeRtl() = profile("short_rtl_200", rtl = true, scale = 2f)

    /** A nameless person shows one complete copyable key and no shortened key title (#3565). */
    @Test fun namelessLight() = profile("nameless_light", nameless = true)

    @Test fun namelessDark() = profile("nameless_dark", nameless = true, dark = true)

    @Test fun namelessAmoled() = profile("nameless_amoled", nameless = true, dark = true, amoled = true)

    /** Every key character stays visible and left to right at double font scale in RTL on a narrow screen. */
    @Test
    @Config(qualifiers = "en-w320dp-h780dp-mdpi")
    fun namelessNarrowLargeRtl() {
        profile("nameless_narrow_rtl_200", nameless = true, rtl = true, scale = 2f, scrollToKey = true)
    }

    /** A native generated heading retains the separate public-key row and keeps the ready badge beside it. */
    @Test fun generatedLight() {
        profile("generated_light", nameless = true, generated = true, ready = true)
        composeRule.onNodeWithText("Quiet Otter", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("person_profile.copy_public_key").assertIsDisplayed()
    }

    /** Generated headings use the existing dark identity typography. */
    @Test fun generatedDark() = profile("generated_dark", nameless = true, generated = true, dark = true)

    /** Generated headings remain legible on the AMOLED surface. */
    @Test fun generatedAmoled() {
        profile("generated_amoled", nameless = true, generated = true, dark = true, amoled = true)
    }

    /** Latin generated names retain their heading and key at double font scale in RTL. */
    @Test
    @Config(qualifiers = "en-w320dp-h780dp-mdpi")
    fun generatedNarrowLargeRtl() {
        profile(
            "generated_narrow_rtl_200",
            nameless = true,
            generated = true,
            rtl = true,
            scale = 2f,
            scrollToKey = true,
        )
        composeRule.onNodeWithText("Quiet Otter", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("person_profile.copy_public_key").assertIsDisplayed()
    }

    @Test fun sharedGroups() = groups("groups", false)

    /** Unavailable roster explains incomplete evidence while keeping known rows. */
    @Test fun partialGroups() = groups("groups_partial", true)

    /** Confirmed empty groups offers the explicit existing Add action. */
    @Test fun emptyGroups() = groups("groups_empty", false, emptyList())

    /** Empty Groups in common uses the same dark borderless AMOLED Add footer. */
    @Test fun emptyGroupsAmoled() = groups("groups_empty_amoled", false, emptyList(), dark = true, amoled = true)

    @Test fun membershipActionsLight() = membershipActions("light")

    @Test fun membershipActionsDark() = membershipActions("dark", dark = true)

    @Test fun membershipActionsAmoled() = membershipActions("amoled", dark = true, amoled = true)

    @Test fun membershipActionsLargeRtl() = membershipActions("large_rtl", rtl = true)

    /** A pending removal occupies the selected row's overflow slot alongside an unchanged sibling. */
    @Test fun membershipRemovalPending() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            ShotsTheme(darkTheme = true) {
                PersonGroupsInCommonContent(
                    rows =
                        listOf(
                            sharedGroupRow(sharedGroupChat("friends", "Friends", "See you at eight", true)),
                            sharedGroupRow(sharedGroupChat("neighbors", "Neighbors", "Thanks for the heads-up", true)),
                        ),
                    unresolved = false,
                    onBack = {},
                    onOpen = {},
                    onAdd = {},
                    onRetry = {},
                    removeLabel = { "Remove River from ${it.title}" },
                    onRemove = {},
                    canRemove = { true },
                    removingGroupId = "friends",
                    appState = ChatRowPortFixtures.state(ApplicationProvider.getApplicationContext()),
                )
            }
        }
        // Capture the indeterminate indicator after its opening sweep has grown.
        composeRule.mainClock.advanceTimeBy(400L)
        composeRule.onNodeWithTag("groups_in_common.removing.friends", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_group_membership_removal_pending.png")
    }

    /** The production destructive confirmation names exact identities with accessible controls. */
    @Test fun membershipConfirmationLight() = membershipConfirmation("light")

    @Test fun membershipConfirmationDark() = membershipConfirmation("dark", dark = true)

    @Test fun membershipConfirmationAmoled() = membershipConfirmation("amoled", dark = true, amoled = true)

    /** Long identity text scrolls without clipping the confirm/cancel controls in large RTL layout. */
    @Test fun membershipConfirmationLargeRtl() = membershipConfirmation("large_rtl", rtl = true)

    /** Renders the actual production dialog; it never creates a native controller or commits membership. */
    @OptIn(ExperimentalRoborazziApi::class)
    private fun membershipConfirmation(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        val fixture = MembershipAuthorityFixture()
        val state = MembershipVisitState(PersonProfileOwner { true })
        val context =
            MembershipRemovalContext(
                PersonSharedGroupRow(fixture.fast.id, "Friends"),
                fixture.account,
                fixture.person,
            )
        try {
            composeRule.setContent {
                ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f, rtl = rtl) {
                    MembershipRemovalConfirmation(
                        fixture.state,
                        state,
                        context,
                        "River",
                        stringResource(R.string.shared_group_remove_person),
                    ) {}
                }
            }
            composeRule.onNodeWithText("Remove River from Friends").assertIsDisplayed()
            composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
            composeRule.onNodeWithTag("confirmation.cancel").assertIsDisplayed()
            composeRule.onNodeWithText(fixture.fast.id).assertDoesNotExist()
            captureScreenRoboImage("src/test/snapshots/shared_group_membership_${name}_confirmation.png")
        } finally {
            fixture.close()
        }
    }

    @OptIn(ExperimentalRoborazziApi::class)
    private fun membershipActions(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
    ) {
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f, rtl = rtl) {
                PersonGroupsInCommonContent(
                    rows = listOf(sharedGroupRow(sharedGroupChat("friends", "Friends", "See you at eight", true))),
                    unresolved = false,
                    onBack = {},
                    onOpen = {},
                    onAdd = {},
                    onRetry = {},
                    removeLabel = { "Remove River from ${it.title}" },
                    onRemove = {},
                    canRemove = { true },
                    appState = ChatRowPortFixtures.state(ApplicationProvider.getApplicationContext()),
                )
            }
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/shared_group_membership_$name.png")
        composeRule.onNodeWithTag("groups_in_common.menu.friends").performClick()
        composeRule.onNodeWithText("Remove River from Friends").assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/shared_group_membership_${name}_menu.png")
    }

    /** Private local editor is scrollable and uses the shared field styling. */
    @Test fun privateDetails() {
        composeRule.setContent {
            WhiteNoiseTheme {
                ContactPrivateDetailsDialog(
                    "Public name",
                    "Local nickname",
                    "Private local note",
                    {},
                    { _, _ -> },
                    viewportInsets = WindowInsets(0),
                )
            }
        }
        capture("private_details")
    }

    /** Uses pure projection values and empty callbacks, with no native effects or private key material. */
    @Suppress("LongParameterList")
    private fun profile(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        scale: Float = 1f,
        busy: Boolean = false,
        self: Boolean = false,
        follow: ProfileFollowRowState = ProfileFollowRowState(true, false, true),
        nameless: Boolean = false,
        generated: Boolean = false,
        scrollToKey: Boolean = false,
        followed: Boolean = false,
        ready: Boolean = false,
        nip05: String = "alice@example.com",
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                LocalFollowedPeople provides followedPeople(followed),
                LocalReadyPeople provides if (ready) ReadyPeople.of(listOf(PERSON_SEED), null) else ReadyPeople.None,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = scale) {
                    PersonProfileContent(
                        startingAs =
                            if (self) {
                                null
                            } else {
                                StartingAccount("a".repeat(64), "Carol", null, "npub1carol")
                            },
                        person =
                            PersonProfilePresentation(
                                if (nameless) (if (generated) "Quiet Otter" else NAMELESS_TITLE) else "Alice",
                                // ProfileSheet passes only a published name; fallbacks never fill this field.
                                if (nameless) "" else "Alice",
                                PERSON_SEED,
                                null,
                                null,
                                false,
                                "Building useful things with friends.",
                                "npub1aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaasyujmmd",
                                nip05,
                                true,
                                "alice@example.com",
                                true,
                                self,
                                titleIsPublicKey = nameless && !generated,
                                publishedNameIsFallback = nameless,
                            ),
                        scroll = rememberScrollState(),
                        follow = follow,
                        busy = busy,
                        fromGroup = false,
                        canPromote = true,
                        showSharedGroups = true,
                        sharedGroupCount = rows.size,
                        copied = false,
                        onBack = {},
                        onMessage = {},
                        onFollow = {},
                        onPrivateDetails = {},
                        onStartGroup = {},
                        onGroupEntry = {},
                        onPromote = {},
                        onCopy = {},
                        onAvatar = {},
                        onBanner = {},
                        onCopyLightning = {},
                        sharedAvatars = { PersonSharedGroupAvatars(rows) },
                    )
                }
            }
        }
        if (scrollToKey) composeRule.onNodeWithTag("person_profile.copy_public_key").performScrollTo()
        capture(name)
    }

    /** Records only supplied native-projection-shaped rows, including partial and empty states. */
    private fun groups(
        name: String,
        unresolved: Boolean,
        data: List<PersonSharedGroupRow> = rows,
        dark: Boolean = false,
        amoled: Boolean = false,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = amoled) {
                PersonGroupsInCommonContent(
                    data,
                    unresolved,
                    {},
                    {},
                    {},
                    {},
                    appState = ChatRowPortFixtures.state(ApplicationProvider.getApplicationContext()),
                )
            }
        }
        capture(name)
    }

    /** Freeze progress animation at one deterministic frame before recording. */
    private fun capture(name: String) {
        composeRule.mainClock.autoAdvance = false
        composeRule.mainClock.advanceTimeByFrame()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/person_profile_$name.png")
    }

    private val rows =
        listOf(
            sharedGroupRow(sharedGroupChat("friends", "Friends", "See you at eight", unread = true)),
            sharedGroupRow(sharedGroupChat("design", "Design", "New icons are in the shared folder")),
            sharedGroupRow(sharedGroupChat("local", "Local community", "Market moves to Saturday this week")),
        )

    /** The followed-people list with the shown person on it when [followed], and empty otherwise. */
    private fun followedPeople(followed: Boolean): FollowedPeople =
        if (followed) FollowedPeople.of(listOf(PERSON_SEED), ownAccountIdHex = null) else FollowedPeople.None

    private companion object {
        /** The shortened key a nameless person is titled by before the profile replaces it with the full key. */
        const val NAMELESS_TITLE = "npub1aaaaaaa…aaaaaaaa"

        /** The shown person's avatar seed, which is also the key the followed-people list matches. */
        const val PERSON_SEED = "public-person"
    }
}
