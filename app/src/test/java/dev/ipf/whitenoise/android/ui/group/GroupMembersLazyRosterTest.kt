package dev.ipf.whitenoise.android.ui.group

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.countComposableRuns
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/** A large group's Members page composes the cards on screen, in the #612 order, not the whole roster. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class GroupMembersLazyRosterTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun openingTwoHundredMembersComposesOnlyTheCardsOnScreen() {
        val fixture = fixture()
        val runs =
            countComposableRuns("ChatInfoMemberCard") {
                render(fixture)
                composeRule.waitForIdle()
            }

        composeRule.onNodeWithTag(MEMBERS_SCREEN).assertIsDisplayed()
        val placed = placedRowTags()
        assertTrue("the page must show member cards, got ${placed.size}", placed.isNotEmpty())
        assertTrue("only the cards on screen are placed, got ${placed.size}", placed.size < MEMBER_COUNT / 4)
        // The eager Column ran ChatInfoMemberCard once per member (200+); lazy composition stays near the screenful.
        assertTrue("first frame composed $runs member cards for ${placed.size} on screen", runs < MEMBER_COUNT / 4)
        assertTrue("every placed card was composed, got $runs runs", runs >= placed.size)
    }

    /** Scrolling to the end of a long list keeps the open search field composed, with its focus and text. */
    @Test
    fun anOpenSearchFieldStaysComposedWhileTheListScrollsAway() {
        val fixture = fixture()
        render(fixture)
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription(context.getString(R.string.search_members)).performClick()
        composeRule.onNodeWithTag(MEMBER_SEARCH).performTextReplacement("ember")
        composeRule.waitForIdle()

        composeRule.onNodeWithTag(MEMBERS_LIST).performScrollToKey(expectedOrder(fixture).last())
        composeRule.waitForIdle()

        assertTrue("the list scrolled past the header", placedRowTags().none { it == rowTag(SELF_HEX) })
        composeRule.onNodeWithTag(MEMBER_SEARCH).assertExists("the open search field left composition")
    }

    @Test
    fun theLazyPageKeepsTheRosterOrderAndTitlesFromTopToBottom() {
        val fixture = fixture()
        render(fixture)
        composeRule.waitForIdle()
        val expected = expectedOrder(fixture)

        val head = placedRowTags()
        assertEquals(expected.take(head.size).map(::rowTag), head)
        head.indices.forEach { assertTitle(expected[it]) }

        composeRule.onNodeWithTag(MEMBERS_LIST).performScrollToKey(expected.last())
        composeRule.waitForIdle()
        val tail = placedRowTags()
        assertEquals(expected.takeLast(tail.size).map(::rowTag), tail)
        expected.takeLast(tail.size).forEach(::assertTitle)
    }

    private fun assertTitle(hex: String) {
        val title = if (hex == SELF_HEX) context.getString(R.string.you) else memberName(hex)
        composeRule
            .onNode(hasTestTag(rowTag(hex)) and hasAnyDescendant(hasText(title)), useUnmergedTree = true)
            .assertExists("row ${rowTag(hex)} must be titled $title")
    }

    /** Member cards currently placed on the Members page, top to bottom. */
    private fun placedRowTags(): List<String> =
        composeRule
            .onAllNodes(memberRow and hasAnyAncestor(hasTestTag(MEMBERS_SCREEN)))
            .fetchSemanticsNodes()
            .sortedBy { it.boundsInRoot.top }
            .map { it.config[SemanticsProperties.TestTag] }

    /** Independent statement of #612: you, then admins, then everyone else; by folded name, then id. */
    private fun expectedOrder(fixture: Fixture): List<String> =
        fixture.members.sortedWith(
            compareBy<String> { it != SELF_HEX }
                .thenBy { it !in ADMINS }
                .thenBy { memberName(it).lowercase(Locale.ROOT) }
                .thenBy { it },
        )

    private fun render(fixture: Fixture) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                GroupDetailsScreen(
                    fixture.state,
                    fixture.controller,
                    onBack = {},
                    onLeft = {},
                    autoOpenMembers = true,
                )
            }
        }
    }

    private fun fixture(): Fixture {
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore =
                    DraftStore(
                        object : DraftPersistence {
                            override fun read(): Map<String, String> = emptyMap()

                            override fun write(
                                key: String,
                                value: String?,
                            ) = Unit
                        },
                    ),
                accountIdHexResolver = { it },
                accounts = accounts(),
                activeAccountRef = ACCOUNT_REF,
                profileReader = { key ->
                    UserProfileMetadataFfi(memberName(key), null, null, null, null, null, null)
                },
                profileDisplayNameReader = { null },
            )
        val members = MEMBERS.shuffled(java.util.Random(MEMBER_COUNT.toLong()))
        val controller =
            ConversationController(
                appState = state,
                initialGroup = group(),
                initialMemberSnapshot =
                    GroupMemberSnapshot(members.map { AppGroupMemberRecordFfi(it, null, it == SELF_HEX) }),
                groupRosterReader = { _, id ->
                    GroupRosterFfi(
                        id,
                        members.map(::memberDetails),
                        1uL,
                        1uL,
                        SelfMembershipFfi.MEMBER,
                        members.size.toUInt(),
                        GroupLifecycleStateFfi.STABLE,
                    )
                },
            )
        awaitFixture {
            controller.retryMembers()
            state.warmProfilePresentationsBlocking(members)
        }
        return Fixture(state, controller, members)
    }

    private fun <T> awaitFixture(block: suspend CoroutineScope.() -> T): T {
        val owner = SupervisorJob()
        val scope = CoroutineScope(owner + Dispatchers.Main.immediate)
        val task = scope.async(block = block)
        try {
            composeRule.waitUntil(5_000) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                task.isCompleted
            }
            return runBlocking { task.await() }
        } finally {
            owner.cancel()
            composeRule.waitUntil(5_000) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                owner.isCompleted
            }
        }
    }

    private fun accounts(): List<AccountSummaryFfi> =
        listOf(
            AccountSummaryFfi(
                label = ACCOUNT_REF,
                accountIdHex = SELF_HEX,
                localSigning = true,
                externalSigning = false,
                signedOut = false,
                running = true,
                unlinked = false,
            ),
        )

    private fun memberDetails(memberHex: String): GroupMemberDetailsFfi =
        GroupMemberDetailsFfi(
            memberIdHex = memberHex,
            account = null,
            local = memberHex == SELF_HEX,
            isAdmin = memberHex in ADMINS,
            isSelf = memberHex == SELF_HEX,
            npub = "npub-$memberHex",
            displayName = null,
        )

    private class Fixture(
        val state: WhiteNoiseAppState,
        val controller: ConversationController,
        val members: List<String>,
    )

    private fun group(): AppGroupRecordFfi =
        AppGroupRecordFfi(
            selfMembership = SelfMembershipFfi.MEMBER,
            groupIdHex = "large-group",
            protocolProfile = AppProtocolProfileFfi.LEGACY,
            profilePresent = false,
            endpoint = "endpoint",
            name = "Large group",
            description = "",
            admins = ADMINS.toList(),
            relays = emptyList(),
            nostrGroupIdHex = "nostr-large-group",
            avatarUrl = null,
            avatarDim = null,
            avatarThumbhash = null,
            imageHashHex = null,
            encryptedMedia =
                AppGroupEncryptedMediaComponentFfi(
                    componentId = 0x8008u,
                    component = "marmot.group.encrypted-media.v1",
                    required = true,
                    version = EncryptedMediaVersionFfi.V1,
                    mediaFormat = "encrypted-media-v1",
                    allowedLocatorKinds = listOf("blossom-v1"),
                    defaultBlobEndpoints = listOf(AppBlobEndpointFfi("blossom-v1", "https://blossom.primal.net")),
                ),
            archived = false,
            pendingConfirmation = false,
            unrecoverable = false,
            welcomerAccountIdHex = null,
            viaWelcomeMessageIdHex = null,
            disappearingMessageSecs = 0uL,
            leaveRequestPending = false,
            leaveRequestedAtMs = null,
            leaveBlocked = false,
            disbanding = false,
            disbanded = false,
            disbandRequest = null,
        )

    private companion object {
        const val MEMBER_COUNT = 200
        const val ACCOUNT_REF = "account-a"
        const val MEMBERS_SCREEN = "chat_info.members_screen"
        const val MEMBERS_LIST = "chat_info.members_list"
        const val MEMBER_SEARCH = "chat_info.member_search"
        const val ROW_PREFIX = "chat_info.member."
        val MEMBERS = (1..MEMBER_COUNT).map { "%064x".format(it) }
        val SELF_HEX = MEMBERS[41]
        val ADMINS = setOf(MEMBERS[7], MEMBERS[120], MEMBERS[199])

        val memberRow =
            SemanticsMatcher("member row") {
                it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(ROW_PREFIX) == true
            }

        fun rowTag(hex: String) = "$ROW_PREFIX$hex"

        /** Names repeat in both cases, so the sort must fold case and fall back to the member id. */
        fun memberName(hex: String): String {
            val n = hex.toInt(16)
            return "${if (n % 2 == 0) "m" else "M"}ember ${(n * 37) % (MEMBER_COUNT / 2)}"
        }
    }
}
