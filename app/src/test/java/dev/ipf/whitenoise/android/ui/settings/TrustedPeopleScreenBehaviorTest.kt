package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AutoFetchHostPolicyFfi
import dev.ipf.marmotkit.AutoFetchNetworkRuleFfi
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.marmotkit.AutomaticFetchPolicyFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatListLiveSubscriptions
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.TrustedFetchLoadStatus
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.presentedRow
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.profile.ProfileTrustedSenderRowState
import dev.ipf.whitenoise.android.ui.profile.profileTrustedSenderRow
import dev.ipf.whitenoise.android.ui.profile.rememberProfileTrustedSenderRowState
import dev.ipf.whitenoise.android.ui.share.member
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap

/**
 * UI behaviour contract for #3375 across Data Usage, Manage trusted people, and Profile Contact settings:
 * audience switching, restricted-empty warning, loading/error/empty distinction, explicit confirmation for
 * keys and suggestions, unambiguous identity for duplicate display names, and shared single-source profile toggle.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1600dp-mdpi")
class TrustedPeopleScreenBehaviorTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val policies = ConcurrentHashMap<String, AutomaticFetchPolicyFfi>()
    private val trusted = ConcurrentHashMap<String, MutableSet<String>>()
    private val follows = ConcurrentHashMap<String, List<String>>()

    @Volatile private var failRead = false

    @Volatile private var failWrite = false

    @Volatile private var failFollows = false
    private lateinit var appState: WhiteNoiseAppState

    private fun awaitCondition(condition: () -> Boolean) {
        composeRule.waitUntil(10_000L) {
            org.robolectric.shadows.ShadowLooper
                .idleMainLooper()
            condition()
        }
        composeRule.waitForIdle()
    }

    @Before
    fun setUp() {
        policies[ACCOUNT_A] = policy(AutoFetchSenderAudienceFfi.ALL_MEMBERS)
        policies[ACCOUNT_B] = policy(AutoFetchSenderAudienceFfi.TRUSTED_ONLY)
        trusted[ACCOUNT_A] = linkedSetOf()
        trusted[ACCOUNT_B] = linkedSetOf(CHARLIE_HEX)
        follows[ACCOUNT_A] = listOf(BOB_HEX)
        follows[ACCOUNT_B] = emptyList()
        appState = buildAppState()
    }

    @After
    fun tearDown() {
        appState.runtimeMirrors.trustedFetch.stop()
        appState.mutationsScope.cancel()
    }

    /** Data Usage switches audience via ChoiceDialog and reflects restricted-empty blocking immediately. */
    @Test
    fun dataUsageAudienceSwitchPersistsAndShowsRestrictedEmptySummary() {
        var openedTrusted = false
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                DataUsageScreen(
                    appState = appState,
                    onBack = {},
                    onOpenTrustedPeople = { openedTrusted = true },
                )
            }
        }
        awaitCondition {
            appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready
        }
        composeRule.onNodeWithText("All senders").assertExists()
        composeRule.onNodeWithTag("data_usage.trusted_audience").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Trusted people only").performClick()
        composeRule.waitForIdle()
        awaitCondition {
            appState.runtimeMirrors.trustedFetch.snapshot.senderAudience == AutoFetchSenderAudienceFfi.TRUSTED_ONLY
        }
        assertEquals(AutoFetchSenderAudienceFfi.TRUSTED_ONLY, policies.getValue(ACCOUNT_A).senderAudience)
        composeRule
            .onNodeWithText(context.getString(R.string.download_trusted_people_empty_restricted), substring = true)
            .assertExists()

        composeRule.onNodeWithTag("data_usage.manage_trusted_people").performScrollTo().performClick()
        assertTrue(openedTrusted)
    }

    /** Restricted-empty notice, opt-in suggestion confirmation (never auto-trusted), and Clear all confirmation. */
    @Test
    fun restrictedEmptyNoticeSuggestionsRequireConfirmationAndClearAllWorks() {
        policies[ACCOUNT_A] = policy(AutoFetchSenderAudienceFfi.TRUSTED_ONLY)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) { TrustedPeopleScreen(appState = appState, onBack = {}) }
        }
        awaitCondition {
            appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready
        }
        composeRule.onNodeWithTag("trusted_people.restricted_empty_notice").assertIsDisplayed()
        // Bob is in follows (suggestions), NOT automatically trusted.
        assertFalse(BOB_HEX in trusted.getValue(ACCOUNT_A))
        composeRule.onNodeWithTag("trusted_people.add_suggestion.$BOB_HEX").performClick()
        // Confirmation dialog is required before persisting.
        assertFalse(BOB_HEX in trusted.getValue(ACCOUNT_A))
        composeRule.onNodeWithTag("trusted_people.confirm_trust").performClick()
        composeRule.waitForIdle()
        awaitCondition { BOB_HEX in appState.runtimeMirrors.trustedFetch.snapshot.trustedSenders }
        assertTrue(BOB_HEX in trusted.getValue(ACCOUNT_A))
        composeRule.onNodeWithTag("trusted_people.restricted_empty_notice").assertDoesNotExist()

        composeRule.onNodeWithTag("trusted_people.clear_all").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("trusted_people.clear_all_confirm").performClick()
        composeRule.waitForIdle()
        awaitCondition {
            appState.runtimeMirrors.trustedFetch.snapshot.trustedSenders
                .isEmpty()
        }
        assertTrue(trusted.getValue(ACCOUNT_A).isEmpty())
    }

    /** Two people with identical display names stay unambiguous via distinct keys and remove independently. */
    @Test
    fun duplicateDisplayNamesKeepDistinctIdentityAndRemoveOnlySelectedKey() {
        trusted[ACCOUNT_A] = linkedSetOf(ALICE_1_HEX, ALICE_2_HEX)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) { TrustedPeopleScreen(appState = appState, onBack = {}) }
        }
        awaitCondition {
            appState.runtimeMirrors.trustedFetch.snapshot.trustedSenders.size == 2
        }
        // Both display "Alice", distinguished by their distinct shortNpub rows.
        assertEquals(2, composeRule.onAllNodesWithText("Alice").fetchSemanticsNodes().size)
        composeRule.onNodeWithText(appState.shortNpub(ALICE_1_HEX)).assertExists()
        composeRule.onNodeWithText(appState.shortNpub(ALICE_2_HEX)).assertExists()

        // Search narrows by hex prefix.
        composeRule.onNodeWithTag("trusted_people.search").performTextInput("bbbb")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("trusted_people.row.$ALICE_1_HEX").assertDoesNotExist()
        composeRule.onNodeWithTag("trusted_people.row.$ALICE_2_HEX").assertExists()

        // Remove only the second Alice.
        composeRule.onNodeWithTag("trusted_people.remove.$ALICE_2_HEX").performClick()
        awaitCondition {
            appState.runtimeMirrors.trustedFetch.snapshot.trustedSenders == setOf(ALICE_1_HEX)
        }
        assertEquals(setOf(ALICE_1_HEX), trusted.getValue(ACCOUNT_A))

        // Search with no matches shows "No results", NOT "No trusted people yet".
        composeRule.onNodeWithTag("trusted_people.search").performTextInput("zzzz")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("trusted_people.no_results").assertExists()
        composeRule.onNodeWithText(context.getString(R.string.trusted_people_empty)).assertDoesNotExist()
    }

    /** Add-by-key validates npub, nostr:npub (any case), self, already-trusted, and hex before confirmation. */
    @Test
    fun addByKeyValidatesInputAndRequiresConfirmation() {
        assertEquals(CHARLIE_HEX, resolveTrustedSenderInput("npub1charlie") { CHARLIE_HEX })
        assertEquals(CHARLIE_HEX, resolveTrustedSenderInput("nostr:npub1charlie") { CHARLIE_HEX })
        assertEquals(CHARLIE_HEX, resolveTrustedSenderInput("NOSTR:npub1charlie") { CHARLIE_HEX })
        assertNull(resolveTrustedSenderInput("   ") { CHARLIE_HEX })

        trusted[ACCOUNT_A] = linkedSetOf(ALICE_1_HEX)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) { TrustedPeopleScreen(appState = appState, onBack = {}) }
        }
        awaitCondition {
            appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready
        }
        composeRule.onNodeWithTag("trusted_people.add").performClick()
        composeRule.onNodeWithTag("trusted_people.add_key_input").performTextInput("not-a-valid-key")
        composeRule.onNodeWithTag("trusted_people.add_key_confirm").performClick()
        composeRule.onNodeWithText(context.getString(R.string.trusted_people_add_invalid_key)).assertExists()

        // Own key rejected.
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        composeRule.onNodeWithTag("trusted_people.add").performClick()
        composeRule.onNodeWithTag("trusted_people.add_key_input").performTextInput(SELF_A_HEX)
        composeRule.onNodeWithTag("trusted_people.add_key_confirm").performClick()
        composeRule.onNodeWithText(context.getString(R.string.trusted_people_add_self_error)).assertExists()

        // Already-trusted key rejected.
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        composeRule.onNodeWithTag("trusted_people.add").performClick()
        composeRule.onNodeWithTag("trusted_people.add_key_input").performTextInput(ALICE_1_HEX)
        composeRule.onNodeWithTag("trusted_people.add_key_confirm").performClick()
        composeRule.onNodeWithText(context.getString(R.string.trusted_people_add_already_trusted)).assertExists()

        // Valid hex key requires explicit confirmation before persisting.
        composeRule.onNodeWithText(context.getString(R.string.cancel)).performClick()
        composeRule.onNodeWithTag("trusted_people.add").performClick()
        composeRule.onNodeWithTag("trusted_people.add_key_input").performTextInput(CHARLIE_HEX)
        composeRule.onNodeWithTag("trusted_people.add_key_confirm").performClick()
        composeRule.onNodeWithTag("trusted_people.confirm_trust").performClick()
        awaitCondition { CHARLIE_HEX in appState.runtimeMirrors.trustedFetch.snapshot.trustedSenders }
        assertTrue(CHARLIE_HEX in trusted.getValue(ACCOUNT_A))
    }

    /** Suggestions exclude blocked peers and never trigger relay profile lookups when rendering private entries. */
    @Test
    fun suggestionsExcludeBlockedPeersAndIdentityRenderingIsLocalOnly() {
        appState.runtimeMirrors.blocks.install(
            dev.ipf.marmotkit.BlockListSnapshotFfi(
                1uL,
                listOf(dev.ipf.marmotkit.BlockedUserFfi(BOB_HEX, isPrivate = false, createdAtMs = 1L)),
            ),
            accountRef = ACCOUNT_A,
        )
        val suggestions =
            trustedSuggestionHexes(
                appState = appState,
                followIds = listOf(BOB_HEX, CHARLIE_HEX, SELF_A_HEX),
                chats = emptyList(),
                selfHex = SELF_A_HEX,
                alreadyTrusted = setOf(ALICE_1_HEX),
            )
        assertEquals(listOf(CHARLIE_HEX), suggestions)

        // Rendering an unknown key must fall back locally without invoking relay refreshProfile.
        val entry = appState.toTrustedPersonEntry("ee".repeat(32))
        assertEquals("ee".repeat(32), entry.pubkeyHex)
        assertTrue(entry.displayName.isNotBlank())
    }

    /** Read error shows retry card instead of an empty list, and retrying recovers once MDK responds. */
    @Test
    fun readErrorShowsRetryAndRecoversDistinctFromEmptyList() {
        failRead = true
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) { TrustedPeopleScreen(appState = appState, onBack = {}) }
        }
        awaitCondition {
            appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Failed
        }
        composeRule.onNodeWithTag("trusted_people.error").assertIsDisplayed()
        composeRule.onNodeWithText(context.getString(R.string.trusted_people_empty)).assertDoesNotExist()

        failRead = false
        composeRule.onNodeWithTag("trusted_people.retry").performClick()
        awaitCondition {
            appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready
        }
        composeRule.onNodeWithText(context.getString(R.string.trusted_people_empty)).assertExists()
    }

    /** Failed follows read says suggestions are missing, and Retry brings them in without leaving the screen. */
    @Test
    fun failedFollowsReadOffersRetryAndRecovers() {
        failFollows = true
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) { TrustedPeopleScreen(appState = appState, onBack = {}) }
        }
        awaitCondition { hasTag("trusted_people.suggestions_retry") }
        assertFalse(hasTag("trusted_people.suggestion.$BOB_HEX"))

        failFollows = false
        composeRule.onNodeWithTag("trusted_people.suggestions_retry").performClick()
        awaitCondition { hasTag("trusted_people.suggestion.$BOB_HEX") }
        assertFalse(hasTag("trusted_people.suggestions_error"))
    }

    /** The screen suggests the other member of a direct chat that the loaded chat list does not hold. */
    @Test
    fun anOlderDirectChatIsSuggestedOnTheScreen() {
        val chats = attachOlderDirectChatWith(CHARLIE_HEX)
        try {
            composeRule.setContent {
                WhiteNoiseTheme(darkTheme = false) { TrustedPeopleScreen(appState = appState, onBack = {}) }
            }
            awaitCondition {
                Snapshot.sendApplyNotifications() // The reads write state outside composition.
                hasTag("trusted_people.suggestion.$CHARLIE_HEX")
            }
            assertFalse(hasTag("trusted_people.suggestions_error"))
        } finally {
            chats.onCleared()
        }
    }

    /** Profile Contact settings toggle shares MDK state, hides for self, and disables while loading or failed. */
    @Test
    fun profileContactSettingsToggleSharesMdkStateAndHidesForSelf() {
        var selfRow: ProfileTrustedSenderRowState? = null
        val gen = appState.runtimeGeneration
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = false) {
                selfRow = rememberProfileTrustedSenderRowState(appState, ACCOUNT_A, gen, SELF_A_HEX, true, false)
                val peerRow = rememberProfileTrustedSenderRowState(appState, ACCOUNT_A, gen, ALICE_1_HEX, false, false)
                if (peerRow != null) SettingsGroup { profileTrustedSenderRow(peerRow) }
            }
        }
        awaitCondition { appState.runtimeMirrors.trustedFetch.snapshot.status == TrustedFetchLoadStatus.Ready }
        assertNull(selfRow)
        val toggle = composeRule.onNodeWithTag("person_profile.trusted_auto_download")
        toggle.assertIsEnabled().assertIsOff().performClick()
        awaitCondition { ALICE_1_HEX in appState.runtimeMirrors.trustedFetch.snapshot.trustedSenders }
        assertTrue(ALICE_1_HEX in trusted.getValue(ACCOUNT_A))
        toggle.assertIsOn()

        // Failed write keeps current toggle value.
        failWrite = true
        toggle.performClick()
        awaitCondition {
            !appState.runtimeMirrors.trustedFetch.snapshot
                .isSenderBusy(ALICE_1_HEX)
        }
        toggle.assertIsOn()
        failWrite = false

        // Loading and failed reads both disable the switch.
        composeRule.runOnIdle {
            appState.runtimeMirrors.trustedFetch.installForTest(ACCOUNT_A, status = TrustedFetchLoadStatus.Loading)
        }
        toggle.assertIsNotEnabled()
        composeRule.runOnIdle {
            appState.runtimeMirrors.trustedFetch.installForTest(ACCOUNT_A, status = TrustedFetchLoadStatus.Failed)
        }
        toggle.assertIsNotEnabled()
        composeRule.onNodeWithText(context.getString(R.string.profile_trusted_auto_download_unavailable)).assertExists()
    }

    private fun hasTag(tag: String) = composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** Attaches an empty loaded chat list whose complete list holds one direct chat with [peerHex]. */
    private fun attachOlderDirectChatWith(peerHex: String): ChatsController {
        val older = presentedRow(OLDER_CHAT)
        val direct = older.copy(row = older.row.copy(conversationKind = ChatConversationKindFfi.DIRECT))
        appState.liveSubscriptionOverrides.chatList =
            ChatListLiveSubscriptions(
                openChatListWindow = { _, _ -> error("no live window") },
                openChats = { _, _ -> error("no live feed") },
                presentedChatList = { _, _ -> listOf(direct) },
            )
        val members = listOf(member(SELF_A_HEX, local = true), member(peerHex, local = false))
        return ChatsController(appState, ACCOUNT_A) { _, _ -> members }.also(appState::attachChatsController)
    }

    private fun buildAppState(): WhiteNoiseAppState {
        val prefs = context.getSharedPreferences("trusted-people-ui-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val accounts =
            listOf(
                UiOtherFixtures.account(ACCOUNT_A, SELF_A_HEX),
                UiOtherFixtures.account(ACCOUNT_B, SELF_B_HEX),
            )
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(UiOtherFixtures.NoDrafts),
            accountIdHexResolver = { null },
            accounts = accounts,
            activeAccountRef = ACCOUNT_A,
            preferences = prefs,
            profileDisplayNameReader = { hex ->
                when (hex.lowercase()) {
                    ALICE_1_HEX, ALICE_2_HEX -> "Alice"
                    BOB_HEX -> "Bob"
                    CHARLIE_HEX -> "Charlie"
                    else -> null
                }
            },
        ).also { state ->
            val field = WhiteNoiseAppState::class.java.getDeclaredField("marmotRuntime")
            field.isAccessible = true
            field.set(state, AppMarmotRuntime("test", nativeProxy()))
            state.runtimeMirrors.blocks.install(
                dev.ipf.marmotkit.BlockListSnapshotFfi(0uL, emptyList()),
                accountRef = ACCOUNT_A,
            )
        }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun nativeProxy(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "automaticFetchPolicy" -> {
                    if (failRead) error("policy read failed")
                    policies.getValue(args!![0] as String)
                }
                "setAutomaticFetchPolicy" -> {
                    if (failWrite) error("policy write failed")
                    policies[args!![0] as String] = args[1] as AutomaticFetchPolicyFfi
                    Unit
                }
                "trustedFetchSenders" -> {
                    if (failRead) error("trusted read failed")
                    trusted.getValue(args!![0] as String).toList()
                }
                "setTrustedFetchSender" -> {
                    if (failWrite) error("trusted write failed")
                    val set = trusted.getValue(args!![0] as String)
                    val hex = args[1] as String
                    if (args[2] as Boolean) set.add(hex) else set.remove(hex)
                    Unit
                }
                "clearTrustedFetchSenders" -> {
                    if (failWrite) error("clear failed")
                    trusted.getValue(args!![0] as String).clear()
                    Unit
                }
                "accountFollows" -> {
                    if (failFollows) error("follows read failed")
                    follows[args!![0] as String].orEmpty()
                }
                "toString" -> "TrustedPeopleUiProxy"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> error("Unexpected native method: ${method.name}")
            }
        } as MarmotInterface

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        val SELF_A_HEX = "11".repeat(32)
        val SELF_B_HEX = "22".repeat(32)
        val ALICE_1_HEX = "aa".repeat(32)
        val ALICE_2_HEX = "bb".repeat(32)
        val BOB_HEX = "cc".repeat(32)
        val CHARLIE_HEX = "dd".repeat(32)
        val OLDER_CHAT = "c3".repeat(32)

        fun policy(audience: AutoFetchSenderAudienceFfi) =
            AutomaticFetchPolicyFfi(
                images = AutoFetchNetworkRuleFfi.ALWAYS,
                videos = AutoFetchNetworkRuleFfi.UNMETERED_ONLY,
                audio = AutoFetchNetworkRuleFfi.ALWAYS,
                files = AutoFetchNetworkRuleFfi.NEVER,
                remoteAvatars = AutoFetchNetworkRuleFfi.ALWAYS,
                senderAudience = audience,
                hostPolicy = AutoFetchHostPolicyFfi.TRUSTED_SERVERS_ONLY,
            )
    }
}
