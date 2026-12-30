package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PeerPqKeyAlertSourceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.observedPeerKey
import dev.ipf.whitenoise.android.ui.common.ProvideWindowLayout
import dev.ipf.whitenoise.android.ui.profile.ProfileSheetChatErrorActions
import dev.ipf.whitenoise.android.ui.profile.ProfileSheetLookalikeTarget
import dev.ipf.whitenoise.android.ui.profile.ProfileSheetMetadata
import dev.ipf.whitenoise.android.ui.profile.ProfileSheetStatusBanners
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.testing.PerformanceTestTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/** Mount the conversation header and protected review with deterministic results at the runtime boundary. */
@OptIn(ExperimentalRoborazziApi::class)
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ConversationPeerKeyWarningScreenshotTest : ShotsComposeTest() {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val detailOpens = AtomicInteger()
    private lateinit var inputModeManager: InputModeManager

    /** An unpinned missing key uses the calmer amber header warning and update prompt on AMOLED. */
    @Test
    fun unpinnedMissingKeyUsesAmberHeaderAndUpdateCopy() {
        val fixture = WarningFixture(context)
        fixture.alert = fixture.alert.copy(pinnedPqKeyHashHex = null)
        val controller = fixture.controller(direct = true)
        mount(fixture, controller = { controller })
        awaitTag("peer.key.header.warning")
        captureScreenRoboImage("src/test/snapshots/peer_key_unpinned_header_dm_amoled.png")

        warning().performClick()
        composeRule
            .onNode(
                hasAnyAncestor(isDialog()) and
                    hasText(copy(R.string.peer_key_missing_named, "\u2068Ada\u2069"), substring = true),
            ).assertIsDisplayed()
        composeRule
            .onNode(
                hasAnyAncestor(isDialog()) and
                    hasText(copy(R.string.peer_key_upgrade_state_named, "\u2068Ada\u2069")),
            ).assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/peer_key_unpinned_header_review_amoled.png")
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        assertEquals(0, fixture.decisions.get())
    }

    /** A normal-width DM retains Search and can close either warning dialog without changing trust. */
    @Test
    fun directMessageHasOneWarningAndReviewNamesThePeer() {
        val fixture = render(direct = true)
        warning().assertIsDisplayed().assertHasClickAction()
        composeRule.onNodeWithTag("peer.key.warning").assertDoesNotExist()
        details().assertIsDisplayed()
        composeRule.onNodeWithTag(CONVERSATION_HEADER_SEARCH_TAG).assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/peer_key_missing_header_dm_amoled.png")

        warning().performClick()
        assertExplainsPinned()
        composeRule.onNodeWithText(copy(R.string.peer_key_hide_notice)).assertIsDisplayed().assertIsEnabled()
        composeRule.onNodeWithText(copy(R.string.peer_key_retry)).assertDoesNotExist()
        captureScreenRoboImage("src/test/snapshots/peer_key_missing_header_review_amoled.png")
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        warning().assertIsDisplayed()
        assertEquals(0, fixture.decisions.get())
    }

    @Test
    fun searchKeepsKeyboardFocusAsWarningAppearsAndClears() {
        val fixture = WarningFixture(context).apply { showAlert = false }
        val controller = fixture.controller()
        mount(fixture, controller = { controller })
        composeRule.runOnIdle { assertTrue(inputModeManager.requestInputMode(InputMode.Keyboard)) }
        val search = composeRule.onNodeWithTag(CONVERSATION_HEADER_SEARCH_TAG)
        val members = composeRule.onNodeWithTag(CONVERSATION_HEADER_MEMBERS_TAG)
        warning().assertDoesNotExist()
        members.assertIsDisplayed()
        search.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        search.assertIsFocused()

        composeRule.runOnIdle {
            fixture.showAlert = true
            fixture.appState.peerKeyChanges.invalidate()
        }
        awaitTag("peer.key.header.warning")
        warning().assertIsDisplayed()
        members.assertDoesNotExist()
        search.assertIsDisplayed().assertIsFocused()

        composeRule.runOnIdle {
            fixture.showAlert = false
            fixture.appState.peerKeyChanges.invalidate()
        }
        awaitTag("peer.key.header.warning", count = 0)
        members.assertIsDisplayed()
        search.assertIsDisplayed().assertIsFocused()
    }

    /** The warning gets the last shortcut slot, while the review keeps its consequence and safe exit visible. */
    @Test
    @Config(qualifiers = "de-w320dp-h400dp-mdpi")
    fun shortLargeRtlKeepsGroupIdentityAndReviewActions() {
        val fixture = render(largeRtl = true)
        val warning = warning().assertIsDisplayed().assertHasClickAction().fetchSemanticsNode()
        assertEquals(48, warning.size.width)
        assertEquals(48, warning.size.height)
        composeRule.onNodeWithTag(CONVERSATION_HEADER_SEARCH_TAG).assertDoesNotExist()
        composeRule.onNodeWithTag(CONVERSATION_HEADER_MEMBERS_TAG).assertDoesNotExist()
        details().assertIsDisplayed()
        composeRule.onNodeWithText(fixture.group.name, useUnmergedTree = true).assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/peer_key_missing_header_group_short_large_rtl.png")

        warning().performClick()
        composeRule.onAllNodesWithText("Ada", substring = true).onFirst().assertIsDisplayed()
        composeRule.onNodeWithText("Nico", substring = true).assertDoesNotExist()
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
        composeRule.onNodeWithTag("confirmation.cancel").assertIsDisplayed()
        captureScreenRoboImage("src/test/snapshots/peer_key_missing_header_review_short_large_rtl.png")
        assertFullyVisible(composeRule.onNodeWithText(shortId(fixture)).performScrollTo())
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        details().performClick()
        assertEquals(1, detailOpens.get())
        assertEquals(0, fixture.decisions.get())
    }

    /** Without a name, the contact's short ID stays reachable above the actions, which never scroll away. */
    @Test
    @Config(qualifiers = "de-w320dp-h400dp-mdpi")
    fun compactUnnamedGroupReviewShowsShortContactId() {
        val fixture = WarningFixture(context, contactName = null)
        val controller = fixture.controller()
        mount(fixture, largeRtl = true, controller = { controller })
        awaitTag("peer.key.header.warning")
        warning().performClick()
        composeRule.onNodeWithText(copy(R.string.peer_key_pinned_missing)).assertIsDisplayed()
        assertFullyVisible(composeRule.onNodeWithText(shortId(fixture)).performScrollTo())
        composeRule.onNodeWithTag("confirmation.confirm").assertIsDisplayed()
        composeRule.onNodeWithTag("confirmation.cancel").assertIsDisplayed().performClick()
        assertEquals(0, fixture.decisions.get())
    }

    /** At 200% in a short held invite, Continue and Not now stay available, and Not now accepts nothing. */
    @Test
    @Config(qualifiers = "de-w320dp-h400dp-mdpi")
    fun shortLargeRtlHeldInviteKeepsBothChoices() {
        val fixture = WarningFixture(context)
        fixture.alert = fixture.alert.copy(source = PeerPqKeyAlertSourceFfi.WELCOME)
        val controller = fixture.controller(held = true)
        mount(fixture, largeRtl = true, controller = { controller })
        awaitText(copy(R.string.peer_key_invite_blocked))
        val accept = composeRule.onNodeWithText(copy(R.string.accept))
        accept.assertIsNotEnabled()
        captureScreenRoboImage("src/test/snapshots/peer_key_held_short_large_rtl.png")
        composeRule.onNodeWithText(copy(R.string.peer_key_details)).performClick()
        assertExplainsPinned()
        composeRule.onNodeWithText(copy(R.string.peer_key_continue)).assertIsDisplayed()
        composeRule.onNodeWithText(copy(R.string.link_request_not_now)).assertIsDisplayed().performClick()
        accept.assertIsNotEnabled()
        assertEquals(0, fixture.decisions.get())
    }

    /** The dialog states why a missing key on a pinned contact needs a device check. */
    private fun assertExplainsPinned() {
        composeRule
            .onNode(hasAnyAncestor(isDialog()) and hasText(copy(R.string.peer_key_pinned_missing_body)))
            .assertExists()
    }

    private fun shortId(fixture: WarningFixture) = IdentityFormatter.short(fixture.peerIdentity)

    /** Partial display is insufficient when the contact's ID has clipped lines. */
    private fun assertFullyVisible(interaction: SemanticsNodeInteraction) {
        val node = interaction.assertIsDisplayed().fetchSemanticsNode()
        assertEquals("The review text is clipped", node.size.height.toFloat(), node.boundsInRoot.height, 0.5f)
    }

    /** The light-theme warning uses its own click target while the group title still opens Details. */
    @Test
    fun warningAndDetailsAreSeparateInLightTheme() {
        render(light = true)
        warning().assertIsDisplayed().assertHasClickAction()
        details().assertIsDisplayed().assertHasClickAction()
        captureScreenRoboImage("src/test/snapshots/peer_key_missing_header_group_light.png")
    }

    /** A failed refresh or decision must leave the known warning available to review. */
    @Test
    fun failedReadRetainsKnownReviewAndFailedDecisionKeepsItOpen() {
        val fixture = render()
        warning().performClick()
        fixture.failReads = true
        fixture.appState.peerKeyChanges.invalidate()
        awaitText(copy(R.string.peer_key_retry))
        composeRule.onNodeWithText(copy(R.string.peer_key_failed)).assertIsDisplayed()

        fixture.failReads = false
        composeRule.onNodeWithText(copy(R.string.peer_key_retry)).performClick()
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText(copy(R.string.peer_key_retry)).fetchSemanticsNodes().isEmpty()
        }
        composeRule.onNodeWithTag("confirmation.confirm").performClick()
        awaitText(copy(R.string.peer_key_failed))
        composeRule.onNode(isDialog()).assertIsDisplayed()
        assertEquals(1, fixture.decisions.get())
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        warning().assertIsDisplayed()
    }

    /** Swapping the normal bar for selection controls must preserve the route's existing observation. */
    @Test
    fun selectionRoundTripKeepsTheSameObservation() {
        val fixture = WarningFixture(context)
        val selection = mutableStateOf(false)
        val controller = fixture.controller()
        mount(fixture, selectionMode = { selection.value }, controller = { controller })
        awaitTag("peer.key.header.warning")
        val reads = fixture.reads.get()
        composeRule.runOnIdle { selection.value = true }
        warning().assertDoesNotExist()
        composeRule.runOnIdle { selection.value = false }
        warning().assertIsDisplayed()
        assertEquals(reads, fixture.reads.get())
    }

    /** Only joined chats use the missing-key triangle. Held invites and changed keys keep their review. */
    @Test
    fun heldWelcomeKeepsSeparateCardAndChangedKeyKeepsFingerprintReview() {
        val fixture = WarningFixture(context)
        fixture.alert = fixture.alert.copy(observedPqKeyHashHex = "b".repeat(64))
        val current = mutableStateOf(fixture.controller())
        mount(fixture, controller = { current.value })
        awaitTag("peer.key.warning")
        warning().assertDoesNotExist()
        composeRule.onNodeWithTag("peer.key.warning").performClick()
        composeRule.onNodeWithText(copy(R.string.peer_key_changed_dialog_title)).assertIsDisplayed()
        composeRule.onNodeWithTag("confirmation.cancel").performClick()

        composeRule.runOnIdle {
            fixture.alert = fixture.alert.copy(source = PeerPqKeyAlertSourceFfi.WELCOME, observedPqKeyHashHex = null)
            current.value = fixture.controller(held = true, resolvingInvite = true)
            fixture.appState.peerKeyChanges.invalidate()
        }
        awaitText(copy(R.string.peer_key_pinned_missing_named, "\u2068Ada\u2069"), substring = true)
        warning().assertDoesNotExist()
        composeRule.runOnIdle { current.value = fixture.controller(held = true) }
        warning().assertDoesNotExist()
        composeRule.onNodeWithText(copy(R.string.peer_key_hide_notice)).assertDoesNotExist()
        awaitText(copy(R.string.peer_key_invite_blocked))
        composeRule.onNodeWithText(copy(R.string.accept)).assertIsNotEnabled()
        composeRule.onNodeWithText(copy(R.string.decline)).assertIsEnabled()
        composeRule.onNodeWithText(copy(R.string.peer_key_details)).performClick()
        assertExplainsPinned()
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        composeRule.onNodeWithText(copy(R.string.accept)).assertIsNotEnabled()
        composeRule.onNodeWithText(copy(R.string.decline)).assertIsEnabled()
        assertEquals(0, fixture.decisions.get())
    }

    /** Profile review keeps the same explanation and can be hidden there. */
    @Test
    fun profileReviewUsesTheSameMissingKeyExplanation() {
        val fixture = WarningFixture(context)
        composeRule.setContent {
            ShotsTheme(darkTheme = true, amoled = true) {
                ProvideWindowLayout {
                    Surface {
                        ProfileSheetStatusBanners(
                            fixture.appState,
                            fixture.accountRef,
                            ProfileSheetLookalikeTarget(
                                targetHex = fixture.alert.accountIdHex,
                                targetIsSelf = false,
                                candidateLabel = "Ada",
                                profile = ProfileSheetMetadata("Ada", null, null, null, null, null),
                            ),
                            errors = ProfileSheetChatErrorActions(null, {}, {}, {}),
                        )
                    }
                }
            }
        }
        awaitTag("peer.key.warning")
        captureScreenRoboImage("src/test/snapshots/peer_key_missing_profile_amoled.png")
        composeRule.onNodeWithText(copy(R.string.peer_key_hide_notice)).assertIsEnabled()
        composeRule.onNodeWithText(copy(R.string.peer_key_details)).performClick()
        assertExplainsPinned()
        composeRule.onNodeWithText(shortId(fixture)).assertExists()
        composeRule.onNodeWithTag("confirmation.cancel").performClick()
        assertEquals(0, fixture.decisions.get())
    }

    private fun copy(
        resource: Int,
        vararg args: Any,
    ) = context.getString(resource, *args)

    private fun warning() = composeRule.onNodeWithTag("peer.key.header.warning")

    private fun details() = composeRule.onNodeWithTag(PerformanceTestTags.OPEN_GROUP_DETAILS)

    private fun awaitTag(
        tag: String,
        count: Int = 1,
    ) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().size == count
        }
    }

    private fun awaitText(
        text: String,
        substring: Boolean = false,
    ) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().size == 1
        }
    }

    /** Wait for the mounted header's asynchronous notice before semantics checks and capture. */
    private fun render(
        direct: Boolean = false,
        largeRtl: Boolean = false,
        light: Boolean = false,
    ): WarningFixture {
        val fixture = WarningFixture(context)
        val controller = fixture.controller(direct = direct)
        mount(fixture, largeRtl = largeRtl, light = light, controller = { controller })
        awaitTag("peer.key.header.warning")
        return fixture
    }

    /** Use the real header and competing shortcuts with the requested window mode. */
    private fun mount(
        fixture: WarningFixture,
        largeRtl: Boolean = false,
        light: Boolean = false,
        selectionMode: () -> Boolean = { false },
        controller: () -> ConversationController,
    ) {
        composeRule.setContent {
            inputModeManager = LocalInputModeManager.current
            ShotsTheme(darkTheme = !light, amoled = !light, rtl = largeRtl, fontScale = if (largeRtl) 2f else 1f) {
                ProvideWindowLayout {
                    Surface(Modifier.fillMaxSize()) {
                        Column {
                            TopBarUnderTest(
                                fixture.appState,
                                controller(),
                                openDetailsDescription = "Open details",
                                compactHeight = largeRtl,
                                selectionMode = selectionMode(),
                                onOpenDetails = { detailOpens.incrementAndGet() },
                            ) { capacity ->
                                ConversationHeaderShortcuts(
                                    listOf(HeaderShortcut.Search, HeaderShortcut.Members),
                                    capacity,
                                    muteControl = null,
                                    onSearch = {},
                                    onMembers = if (controller().isDm) null else ({}),
                                )
                            }
                            if (controller().inviteBlocksHistory) {
                                InvitationActions(
                                    inviterName = "Nico",
                                    mutationInFlight = false,
                                    keyCheck = rememberInviteKeyCheck(fixture.appState, controller()),
                                    retryKeys = fixture.appState.peerKeyChanges::invalidate,
                                    onAccept = { error("A blocked fixture invitation cannot be accepted") },
                                    onDecline = {},
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private class WarningFixture(
    context: Context,
    contactName: String? = "Ada",
) {
    private val accountId = "ee".repeat(32)
    val accountRef = "fixture"
    private val inviterId = "ff".repeat(32)
    val group =
        topBarTestGroup("d".repeat(64), accountId).copy(
            name = "Mountain walkers",
            welcomerAccountIdHex = inviterId,
        )
    private val members =
        listOf(
            AppGroupMemberRecordFfi(accountId, accountRef, true),
            AppGroupMemberRecordFfi("a".repeat(64), "peer", false),
        )
    val peerIdentity = "npub1" + "a".repeat(58)
    val decisions = AtomicInteger()
    val reads = AtomicInteger()

    @Volatile var alert = observedPeerKey().copy(observedPqKeyHashHex = null)

    @Volatile var showAlert = true

    @Volatile var failReads = false
    val appState =
        topBarTestAppState(context, accountRef, accountId).also { state ->
            WhiteNoiseAppState::class.java
                .getDeclaredField("marmotRuntime")
                .apply { isAccessible = true }
                .set(state, AppMarmotRuntime(rootPath = "test", marmot = native()))
            contactName?.let { state.setContactNickname(alert.accountIdHex, it) }
            state.setContactNickname(inviterId, "Nico")
        }

    /** Seed the same roster for each route, so the invite state drives the presentation switch. */
    fun controller(
        direct: Boolean = false,
        held: Boolean = false,
        resolvingInvite: Boolean = false,
    ) = ConversationController(
        appState = appState,
        initialGroup = group.copy(name = if (direct) "" else group.name, pendingConfirmation = held),
        initialMemberSnapshot = GroupMemberSnapshot(members),
        initialInviteConfirmationUnresolved = resolvingInvite,
    )

    /** Stub only the native boundary and count attempted reads and decisions from the real UI. */
    private fun native(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "peerPqKeyAlerts" -> {
                    reads.incrementAndGet()
                    check(!failReads)
                    if (showAlert) listOf(alert) else emptyList()
                }
                "npub" -> peerIdentity
                "groupDetails" -> details()
                "confirmPeerPqKey", "dismissPeerPqKeyAlert" -> {
                    decisions.incrementAndGet()
                    error("Decision failed in fixture")
                }
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "PeerKeyHeaderRuntime"
                else -> error("Unexpected peer warning fixture read: ${method.name}")
            }
        } as MarmotInterface

    /** The test group's details with no members and a stable MLS state. */
    private fun details() =
        GroupDetailsFfi(
            group = group,
            members = emptyList(),
            mlsState =
                AppGroupMlsStateFfi(
                    groupIdHex = group.groupIdHex,
                    protocolProfile = AppProtocolProfileFfi.CURRENT,
                    lifecycleState = GroupLifecycleStateFfi.STABLE,
                    epoch = 0uL,
                    memberCount = members.size.toUInt(),
                    unrecoverable = false,
                    requiredAppComponents = emptyList(),
                    disbandingEnabled = false,
                    disbanding = false,
                    disbandingBlockers = emptyList(),
                    disbandRequest = null,
                    encryptionStatus = GroupEncryptionStatusFfi.UNAVAILABLE,
                ),
        )
}
