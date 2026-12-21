package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.IntRect
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.SendAcceptDispositionFfi
import dev.ipf.marmotkit.SendMaintenanceDispositionFfi
import dev.ipf.marmotkit.SendSummaryFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.RemoteGiphyMedia
import dev.ipf.whitenoise.android.media.RemoteGiphyAutoLoadSession
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.stateBAccount
import dev.ipf.whitenoise.android.ui.common.LocalControlHandoffEndpointCurrent
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.membersSnapshot
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerAttachmentMenu
import dev.ipf.whitenoise.android.ui.conversation.composer.ComposerGate
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies #5860: the Search GIFs attachment-menu and toolbar launcher appears immediately on frame 1 when the
 * composer is active (including before roster verification, during route-transition freeze, and while the DM
 * block-list mirror is unresolved), while sheet dismissal, stale-latch prevention, and send-time safety guards remain
 * enforced.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class ConversationGiphyPickerAvailabilityTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Resets session GIPHY approvals before each test. */
    @Before
    fun setUp() {
        RemoteGiphyAutoLoadSession.clear()
    }

    /** Clears session GIPHY approvals after each test. */
    @After
    fun tearDown() {
        RemoteGiphyAutoLoadSession.clear()
    }

    /**
     * A cold positively seeded member chat (`membersVerified == false`, `canSendMessages == false`) immediately
     * exposes `onSearchGifs`, renders Search GIFs in the attachment menu, and sends picked GIFs without waiting for
     * `refreshMembers()`.
     */
    @Test
    fun unverifiedSeededMemberShowsGifButtonImmediatelyAndSendsPickedGif() {
        val fixture = ZeroFetchGuardFixtures.newFixture()
        val publishedTexts = CopyOnWriteArrayList<String>()
        val accepted = AtomicInteger(0)
        val settled = AtomicBoolean(false)
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = group(pending = false, name = "Cold Group"),
                initialMemberSnapshot = membersSnapshot(SENDER_HEX),
                textPublisher = { _, _, _, text ->
                    publishedTexts += text
                    publishedSummary()
                },
            )
        try {
            assertFalse("fresh member controller starts unverified", controller.membersVerified)
            assertTrue("member chat is positively seeded", controller.seededSelfMember)
            assertFalse("canSendMessages stays false until refreshMembers completes", controller.canSendMessages)

            val launcher = mountGiphyPickerWithMenu(controller, "origin-cold") { accepted.incrementAndGet() }
            assertNotNull("Search GIFs launcher must be ready before membersVerified", launcher)
            val gifLabel = ApplicationProvider.getApplicationContext<Context>().getString(R.string.giphy_search_title)
            composeRule.onNodeWithText(gifLabel).assertIsDisplayed()

            sendPickedGiphy(
                controller = controller,
                wireText = TEST_GIPHY_WIRE,
                onAccepted = { accepted.incrementAndGet() },
                onSettled = { settled.set(true) },
            )
            awaitFlag(settled)
            assertEquals(1, accepted.get())
            assertEquals(listOf(TEST_GIPHY_WIRE), publishedTexts.toList())
            assertTrue(
                "accepted seeded send must approve URL in session",
                RemoteGiphyAutoLoadSession.isApproved(
                    controller.boundAccountRef,
                    controller.group.groupIdHex,
                    TEST_GIPHY_URL,
                ),
            )
        } finally {
            controller.onCleared()
            fixture.close()
        }
    }

    /**
     * An early tap during uninterrupted entry opens `GiphySearchSheet` once the transition settles, whereas backing
     * out (`LocalControlHandoffEndpointCurrent == false`) and reopening the retained route while
     * `freezeRoutePresentation` stays true clears the early tap so the sheet stays closed on the second visit.
     */
    @Test
    fun earlyTapDuringEntryOpensOnSettleUnlessBackClearsRetainedRoute() {
        val fixture = ZeroFetchGuardFixtures.newFixture()
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = group(pending = false, name = "Retained Route Chat"),
                initialMemberSnapshot = membersSnapshot(SENDER_HEX),
            )
        var routeTarget by mutableStateOf(true)
        var presentation by mutableStateOf(GiphyPickerPresentation(freezeRoutePresentation = true))
        var launcher: (() -> Unit)? = null
        val privacyNotice =
            ApplicationProvider.getApplicationContext<Context>().getString(R.string.giphy_search_privacy)
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    CompositionLocalProvider(LocalControlHandoffEndpointCurrent provides routeTarget) {
                        launcher =
                            rememberConversationGiphyPicker(
                                controller,
                                "origin-retained-route",
                                ComposerGate.COMPOSER,
                                presentation,
                                onAccepted = {},
                                apiKey = TEST_API_KEY,
                            )
                    }
                }
            }
            composeRule.waitForIdle()

            // Tap during entry -> Back -> reopen same retained route while freeze stays true -> settle: stays closed.
            composeRule.runOnIdle { requireNotNull(launcher).invoke() }
            routeTarget = false
            composeRule.waitForIdle()
            routeTarget = true
            composeRule.waitForIdle()
            presentation = GiphyPickerPresentation()
            composeRule.waitForIdle()
            assertSheetClosed(privacyNotice)

            // Uninterrupted entry tap while frozen opens cleanly as soon as transition freeze clears.
            presentation = GiphyPickerPresentation(freezeRoutePresentation = true)
            composeRule.waitForIdle()
            composeRule.runOnIdle { requireNotNull(launcher).invoke() }
            composeRule.waitForIdle()
            assertSheetClosed(privacyNotice)
            presentation = GiphyPickerPresentation()
            composeRule.waitForIdle()
            composeRule.onNodeWithText(privacyNotice).assertIsDisplayed()
        } finally {
            controller.onCleared()
            fixture.close()
        }
    }

    /**
     * Route-transition freeze keeps the launcher visible while routed-away taps and `launcherAvailable` cycles during
     * transition freeze never latch `open = true` to pop open later.
     */
    @Test
    fun transitionFreezeAndRoutedAwayPreventStaleOpenLatch() {
        val fixture = ZeroFetchGuardFixtures.newFixture()
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = group(pending = false, name = "Transition Chat"),
                initialMemberSnapshot = membersSnapshot(SENDER_HEX),
            )
        var gate by mutableStateOf(ComposerGate.COMPOSER)
        var presentation by mutableStateOf(GiphyPickerPresentation(freezeRoutePresentation = true))
        var launcher: (() -> Unit)? = null
        val privacyNotice =
            ApplicationProvider.getApplicationContext<Context>().getString(R.string.giphy_search_privacy)
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    launcher =
                        rememberConversationGiphyPicker(
                            controller,
                            "origin-transition-latch",
                            gate,
                            presentation,
                            onAccepted = {},
                            apiKey = TEST_API_KEY,
                        )
                }
            }
            composeRule.waitForIdle()
            assertNotNull("launcher stays available during freezeRoutePresentation", launcher)

            // Click while frozen, then cycle launcherAvailable false -> true before freeze clears: no stale pop-open.
            composeRule.runOnIdle { requireNotNull(launcher).invoke() }
            gate = ComposerGate.BLOCKED
            composeRule.waitForIdle()
            assertNull("BLOCKED gate hides launcher", launcher)
            gate = ComposerGate.COMPOSER
            presentation = GiphyPickerPresentation()
            composeRule.waitForIdle()
            assertSheetClosed(privacyNotice)

            // Routed-away click never latches open for when returning to the conversation.
            presentation = GiphyPickerPresentation(transcriptRoutedAway = true)
            composeRule.waitForIdle()
            composeRule.runOnIdle { requireNotNull(launcher).invoke() }
            presentation = GiphyPickerPresentation()
            composeRule.waitForIdle()
            assertSheetClosed(privacyNotice)
        } finally {
            controller.onCleared()
            fixture.close()
        }
    }

    /**
     * Opening `GiphySearchSheet` and then hitting transition freeze, routed-away, or a confirmed DM block
     * (`ComposerGate.BLOCKED`) clears `open` so the sheet closes and stays closed on return.
     */
    @Test
    fun transitionFreezeRoutedAwayAndConfirmedDmBlockCloseOpenSheet() {
        val fixture = ZeroFetchGuardFixtures.newFixture()
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = group(pending = false, name = "Transition Chat"),
                initialMemberSnapshot = membersSnapshot(SENDER_HEX),
            )
        var gate by mutableStateOf(ComposerGate.COMPOSER)
        var presentation by mutableStateOf(GiphyPickerPresentation())
        var launcher: (() -> Unit)? = null
        val privacyNotice =
            ApplicationProvider.getApplicationContext<Context>().getString(R.string.giphy_search_privacy)
        try {
            composeRule.setContent {
                WhiteNoiseTheme {
                    launcher =
                        rememberConversationGiphyPicker(
                            controller,
                            "origin-transition-close",
                            gate,
                            presentation,
                            onAccepted = {},
                            apiKey = TEST_API_KEY,
                        )
                }
            }
            composeRule.waitForIdle()
            assertOpenSheetClearsOn(privacyNotice, { launcher }) {
                presentation = GiphyPickerPresentation(freezeRoutePresentation = true)
                composeRule.waitForIdle()
                presentation = GiphyPickerPresentation()
            }
            assertOpenSheetClearsOn(privacyNotice, { launcher }) {
                presentation = GiphyPickerPresentation(transcriptRoutedAway = true)
                composeRule.waitForIdle()
                presentation = GiphyPickerPresentation()
            }
            assertOpenSheetClearsOn(privacyNotice, { launcher }) {
                gate = ComposerGate.BLOCKED
            }
            assertNull("confirmed DM block must remove launcher", launcher)
        } finally {
            controller.onCleared()
            fixture.close()
        }
    }

    /**
     * With an unresolved DM block-list mirror under `ComposerGate.COMPOSER`, the launcher stays visible without pop-in,
     * while `sendPickedGiphy` fails closed after awaiting mutation settlement: `onAccepted` does not fire (so the
     * picker stays open), nothing publishes, and the URL is not approved in session.
     */
    @Test
    fun unresolvedDmBlockMirrorKeepsLauncherVisibleButRefusesSendAndSessionApproval() {
        val fixture = unresolvedBlockFixture()
        val published = AtomicInteger(0)
        val accepted = AtomicInteger(0)
        val settled = AtomicBoolean(false)
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup = group(pending = false, name = ""),
                initialIsDm = true,
                initialMemberSnapshot = membersSnapshot(SENDER_HEX),
                textPublisher = { _, _, _, _ ->
                    published.incrementAndGet()
                    publishedSummary()
                },
            )
        try {
            val launcher = mountGiphyPickerWithMenu(controller, "origin-dm") {}
            assertNotNull("DM launcher must not pop in behind unresolved block mirror", launcher)

            sendPickedGiphy(
                controller = controller,
                wireText = TEST_GIPHY_WIRE,
                onAccepted = { accepted.incrementAndGet() },
                onSettled = { settled.set(true) },
            )
            awaitFlag(settled)
            assertEquals("unresolved DM block mirror must not accept or close sheet", 0, accepted.get())
            assertEquals("unresolved DM block mirror must refuse send", 0, published.get())
            assertFalse(
                "refused DM send must not approve session URL",
                RemoteGiphyAutoLoadSession.isApproved(
                    controller.boundAccountRef,
                    controller.group.groupIdHex,
                    TEST_GIPHY_URL,
                ),
            )
        } finally {
            controller.onCleared()
            fixture.close()
        }
    }

    /**
     * Non-composer gates, active editing, retired ownership, read-only windows, and blank API keys hide the launcher;
     * a removed member refuses `sendPickedGiphy` with zero publication and zero session URL approval.
     */
    @Test
    fun blockedGatesEditingKeylessBuildsAndRemovedMemberRefuseLauncherAndSend() {
        for (gate in ComposerGate.entries.filterNot { it == ComposerGate.COMPOSER }) {
            assertFalse(
                "gate $gate must hide GIPHY launcher",
                giphyPickerLauncherAvailable(true, gate, true, false, true),
            )
        }
        assertFalse(giphyPickerLauncherAvailable(false, ComposerGate.COMPOSER, true, false, true))
        assertFalse(giphyPickerLauncherAvailable(true, ComposerGate.COMPOSER, false, false, true))
        assertFalse(giphyPickerLauncherAvailable(true, ComposerGate.COMPOSER, true, true, true))
        assertFalse(giphyPickerLauncherAvailable(true, ComposerGate.COMPOSER, true, false, false))
        assertTrue(giphyPickerLauncherAvailable(true, ComposerGate.COMPOSER, true, false, true))

        val fixture = ZeroFetchGuardFixtures.newFixture()
        val published = AtomicInteger(0)
        val accepted = AtomicInteger(0)
        val settled = AtomicBoolean(false)
        val controller =
            ConversationController(
                appState = fixture.state,
                initialGroup =
                    group(pending = false, name = "Removed Group").copy(selfMembership = SelfMembershipFfi.REMOVED),
                textPublisher = { _, _, _, _ ->
                    published.incrementAndGet()
                    publishedSummary()
                },
            )
        try {
            sendPickedGiphy(
                controller = controller,
                wireText = TEST_GIPHY_WIRE,
                onAccepted = { accepted.incrementAndGet() },
                onSettled = { settled.set(true) },
            )
            awaitFlag(settled)
            assertEquals(0, accepted.get())
            assertEquals(0, published.get())
            assertFalse(
                "removed member must not approve session URL",
                RemoteGiphyAutoLoadSession.isApproved(
                    controller.boundAccountRef,
                    controller.group.groupIdHex,
                    TEST_GIPHY_URL,
                ),
            )
        } finally {
            controller.onCleared()
            fixture.close()
        }
    }

    /** Opens `GiphySearchSheet` via [launcher], applies [transition], and verifies the sheet stays closed afterward. */
    private fun assertOpenSheetClearsOn(
        privacyNotice: String,
        launcher: () -> (() -> Unit)?,
        transition: () -> Unit,
    ) {
        composeRule.runOnIdle { requireNotNull(launcher()).invoke() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(privacyNotice).assertIsDisplayed()
        transition()
        composeRule.waitForIdle()
        assertSheetClosed(privacyNotice)
    }

    /** Asserts that `GiphySearchSheet` is not mounted by checking its disclosure text is absent. */
    private fun assertSheetClosed(privacyNotice: String) {
        assertTrue(
            "GiphySearchSheet must remain closed",
            composeRule.onAllNodesWithText(privacyNotice).fetchSemanticsNodes().isEmpty(),
        )
    }

    /** Waits until an async mutation barrier flag becomes true. */
    private fun awaitFlag(flag: AtomicBoolean) {
        composeRule.waitUntil(WAIT_MS) {
            composeRule.waitForIdle()
            flag.get()
        }
    }

    /** Mounts the GIPHY picker and attachment menu under `ComposerGate.COMPOSER`, returning the launcher callback. */
    private fun mountGiphyPickerWithMenu(
        controller: ConversationController,
        origin: String,
        onAccepted: () -> Unit,
    ): (() -> Unit)? {
        var launcher: (() -> Unit)? = null
        composeRule.setContent {
            WhiteNoiseTheme {
                launcher =
                    rememberConversationGiphyPicker(
                        controller,
                        origin,
                        ComposerGate.COMPOSER,
                        GiphyPickerPresentation(),
                        onAccepted = onAccepted,
                        apiKey = TEST_API_KEY,
                    )
                ComposerAttachmentMenu(
                    anchorBounds = { IntRect(0, 600, 100, 680) },
                    expanded = true,
                    onDismiss = {},
                    onCamera = {},
                    onGallery = {},
                    onFiles = {},
                    onLocation = {},
                    onUser = {},
                    onContact = {},
                    onSearchGifs = launcher,
                )
            }
        }
        composeRule.waitForIdle()
        return launcher
    }

    /** Builds a fixture whose block-list mirror is intentionally unresolved, as during cold startup. */
    private fun unresolvedBlockFixture(): MediaDownloadIntegrationFixture =
        MediaDownloadIntegrationFixture(
            accounts = listOf(stateBAccount(ACCOUNT, ACCOUNT_ID).copy(running = true)),
            accountIdHexResolver = { candidate ->
                when (candidate) {
                    ACCOUNT, ACCOUNT_ID -> ACCOUNT_ID
                    SENDER_HEX -> SENDER_HEX
                    else -> null
                }
            },
            seedEmptyBlockList = false,
        )

    /** Builds a synthetic published [SendSummaryFfi] for local unit-test text publishers. */
    private fun publishedSummary(): SendSummaryFfi =
        SendSummaryFfi(
            1u,
            listOf("cc".repeat(32)),
            SendAcceptDispositionFfi.PUBLISHED,
            SendMaintenanceDispositionFfi.READY,
        )

    private companion object {
        const val WAIT_MS = 5_000L
        const val TEST_API_KEY = "test-giphy-key"
        const val TEST_GIPHY_URL = "https://media.giphy.com/media/abc123/giphy.gif"
        val TEST_GIPHY_WIRE = RemoteGiphyMedia(TEST_GIPHY_URL, attribution = null).wireText()
    }
}
