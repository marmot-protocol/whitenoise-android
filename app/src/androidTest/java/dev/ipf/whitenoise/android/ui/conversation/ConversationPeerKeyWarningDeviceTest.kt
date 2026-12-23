package dev.ipf.whitenoise.android.ui.conversation

import android.content.Context
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupEncryptionStatusFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PeerPqKeyAlertFfi
import dev.ipf.marmotkit.PeerPqKeyAlertSourceFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.ConversationTimelineTestIds
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.HeaderShortcut
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.conversationTimelineTestGroup
import dev.ipf.whitenoise.android.ui.common.LocalWindowLayout
import dev.ipf.whitenoise.android.ui.common.WindowLayout
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Exercises the production warning and shortcut focus in an Android activity and dialog. */
@RunWith(AndroidJUnit4::class)
class ConversationPeerKeyWarningDeviceTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var inputModeManager: InputModeManager

    /** A hardware key leaves touch mode before Search takes focus and the warning displaces Members. */
    @Test
    fun searchKeepsKeyboardFocusAsWarningAppearsAndClears() {
        val fixture = mount(showWarning = false)
        val search = composeRule.onNodeWithTag(CONVERSATION_HEADER_SEARCH_TAG)
        val members = composeRule.onNodeWithTag(CONVERSATION_HEADER_MEMBERS_TAG)
        members.assertIsDisplayed()
        composeRule.onNodeWithTag(WARNING_TAG).assertDoesNotExist()
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_TAB)
        composeRule.runOnIdle { assertEquals(InputMode.Keyboard, inputModeManager.inputMode) }
        search.performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        search.assertIsFocused()

        composeRule.runOnIdle { fixture.setWarning(true) }
        awaitWarning(count = 1)
        composeRule.onNodeWithTag(WARNING_TAG).assertIsDisplayed()
        members.assertDoesNotExist()
        search.assertIsDisplayed().assertIsFocused()

        composeRule.runOnIdle { fixture.setWarning(false) }
        awaitWarning(count = 0)
        members.assertIsDisplayed()
        search.assertIsDisplayed().assertIsFocused()
        fixture.assertNoTrustWrites()
    }

    /** The compact review puts the visible short identity before the confirmation in native scroll order. */
    @Test
    fun compactUnnamedGroupReviewShowsShortContactIdBeforeAccept() {
        val fixture = mount(showWarning = true, compact = true)
        awaitWarning(count = 1)
        composeRule.onNodeWithTag(WARNING_TAG).performTouchInput { click() }
        composeRule.onNode(isDialog()).assertIsDisplayed()
        val observation = composeRule.activity.getString(R.string.peer_key_review_missing_unnamed)
        composeRule.onNodeWithText(observation, substring = true).assertIsDisplayed()

        val shortId = composeRule.onNodeWithText(IdentityFormatter.short(PEER_NPUB))
        val visibleIdentity = shortId.performScrollTo().assertIsDisplayed().fetchSemanticsNode()
        assertEquals(visibleIdentity.size.height.toFloat(), visibleIdentity.boundsInRoot.height, 0.5f)
        val confirm =
            composeRule
                .onNodeWithTag("confirmation.confirm")
                .performScrollTo()
                .assertIsDisplayed()
                .fetchSemanticsNode()
        val identity = shortId.fetchSemanticsNode()
        assertTrue(
            "The short contact ID must be above Accept change",
            identity.positionInRoot.y + identity.size.height <= confirm.positionInRoot.y,
        )
        val fullId =
            composeRule
                .onNodeWithText(PEER_NPUB)
                .performScrollTo()
                .assertIsDisplayed()
                .fetchSemanticsNode()
        assertEquals(fullId.size.height.toFloat(), fullId.boundsInRoot.height, 0.5f)
        composeRule.onNodeWithTag("confirmation.cancel").assertIsDisplayed().performTouchInput { click() }
        composeRule.onNode(isDialog()).assertDoesNotExist()
        composeRule.onNodeWithTag(WARNING_TAG).assertIsDisplayed()
        fixture.assertNoTrustWrites()
    }

    /** Set the fixture window class and text size locally while preserving the system's device settings. */
    private fun mount(
        showWarning: Boolean,
        compact: Boolean = false,
    ): PeerKeyDeviceFixture {
        val context = composeRule.activity.applicationContext
        val fixture = composeRule.runOnUiThread { PeerKeyDeviceFixture(context, showWarning) }
        val viewport = if (compact) DpSize(320.dp, 400.dp) else DpSize(360.dp, 780.dp)
        composeRule.setContent {
            inputModeManager = LocalInputModeManager.current
            WhiteNoiseTheme(fontScale = if (compact) 2f else 1f) {
                CompositionLocalProvider(
                    LocalWindowLayout provides WindowLayout.fromSize(viewport),
                    LocalDensity provides Density(LocalDensity.current.density, fontScale = 1f),
                ) {
                    Box(Modifier.sizeIn(maxWidth = viewport.width, maxHeight = viewport.height)) {
                        ConversationTopBar(
                            selectionMode = false,
                            selectedCount = 0,
                            onCloseSelection = {},
                            searchOpen = false,
                            searchQuery = "",
                            onSearchQueryChange = {},
                            onClearSearch = {},
                            onCloseSearch = {},
                            onSearchAction = {},
                            searchFocusRequester = remember { FocusRequester() },
                            appState = fixture.appState,
                            controller = fixture.controller,
                            groupTitleCopy = GroupTitleCopy.Default,
                            openedAsDmHint = false,
                            openDetailsDescription = "Open details",
                            onOpenDetails = {},
                            onBack = {},
                            compactHeight = compact,
                        ) { capacity ->
                            ConversationHeaderShortcuts(
                                shortcuts = listOf(HeaderShortcut.Search, HeaderShortcut.Members),
                                capacity = capacity,
                                muteControl = null,
                                onSearch = { error("Search should receive focus without opening") },
                                onMembers = {},
                            )
                        }
                    }
                }
            }
        }
        return fixture
    }

    /** Warning refresh happens off the main thread through the production read path. */
    private fun awaitWarning(count: Int) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(WARNING_TAG).fetchSemanticsNodes().size == count
        }
    }
}

/** The only changing input is a local read result for one unnamed group member. */
private class PeerKeyDeviceFixture(
    context: Context,
    showWarning: Boolean,
) {
    private val group = conversationTimelineTestGroup()
    private val owner = ConversationTimelineTestIds.ACCOUNT_ID
    private val label = ConversationTimelineTestIds.ACCOUNT_REF
    private val members =
        listOf(AppGroupMemberRecordFfi(owner, label, true), AppGroupMemberRecordFfi(PEER_ID, "contact", false))
    private val alert =
        PeerPqKeyAlertFfi(PEER_ID, null, "e".repeat(64), group.groupIdHex, 1u, PeerPqKeyAlertSourceFfi.COMMIT, 10uL)
    private val trustWrites = AtomicInteger()
    private val unexpectedCall = AtomicReference<String?>()

    @Volatile private var returnsWarning = showWarning

    val appState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(NoOpDraftPersistence),
            accountIdHexResolver = { ref -> owner.takeIf { ref == label } },
            accounts = listOf(AccountSummaryFfi(label, owner, true, false, false, true, false)),
            activeAccountRef = label,
            profileReader = { null },
            profileDisplayNameReader = { null },
            npubPresentationReader = { id -> PEER_NPUB.takeIf { id == PEER_ID } },
            profileRefreshRequest = {},
            marmotRuntimeFactory = { error("The warning fixture must not open a native runtime") },
            initialMarmotRuntime = AppMarmotRuntime("peer-key-warning-device", native()),
            preferences = context.getSharedPreferences("peer-key-warning-device", Context.MODE_PRIVATE),
        )
    val controller = ConversationController(appState, group, initialMemberSnapshot = GroupMemberSnapshot(members))

    /** Use the same invalidation signal as an incoming native alert. */
    fun setWarning(visible: Boolean) {
        returnsWarning = visible
        appState.peerKeyChanges.invalidate()
    }

    /** Cancel and focus changes must have no side effects on trust, even if the UI catches a native error. */
    fun assertNoTrustWrites() {
        assertEquals(0, trustWrites.get())
        assertNull("Unexpected operation at the MarmotKit boundary", unexpectedCall.get())
    }

    /** Implement the warning's reads while rejecting all attempts to change trust. */
    private fun native(): MarmotInterface {
        val type = MarmotInterface::class.java
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
            when (val name = method.name.substringBefore('-')) {
                "peerPqKeyAlerts" -> if (returnsWarning) listOf(alert) else emptyList()
                "groupDetails" -> groupDetails()
                "npub" -> PEER_NPUB
                "defaultProfilePseudonym" -> null
                "recordHostPerformance", "recordHostTiming" -> Unit
                "confirmPeerPqKey", "dismissPeerPqKeyAlert" -> {
                    trustWrites.incrementAndGet()
                    error("Trust mutation is forbidden in this fixture")
                }
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "PeerKeyWarningDeviceRuntime"
                else -> {
                    unexpectedCall.compareAndSet(null, name)
                    error("Unexpected warning fixture operation: $name")
                }
            }
        } as MarmotInterface
    }

    /** Report the group as joined so the warning follows the conversation-header path. */
    private fun groupDetails() =
        GroupDetailsFfi(
            group = group,
            members = emptyList(),
            mlsState =
                AppGroupMlsStateFfi(
                    groupIdHex = group.groupIdHex,
                    protocolProfile = group.protocolProfile,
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

private const val WARNING_TAG = "peer.key.header.warning"
private val PEER_ID = "dd".repeat(32)
private val PEER_NPUB = "npub1" + "a".repeat(58)
