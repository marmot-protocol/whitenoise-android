package dev.ipf.whitenoise.android.ui.common

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.core.isCanonicalNpub
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.ui.account.AccountSelectorAccountState
import dev.ipf.whitenoise.android.ui.account.AccountSelectorState
import dev.ipf.whitenoise.android.ui.account.ProfileSwitcherSheet
import dev.ipf.whitenoise.android.ui.chats.newchat.CandidateKeyPlacement
import dev.ipf.whitenoise.android.ui.chats.newchat.PersonRow
import dev.ipf.whitenoise.android.ui.chats.newchat.candidateKeyPlacement
import dev.ipf.whitenoise.android.ui.conversation.share.SharedUser
import dev.ipf.whitenoise.android.ui.conversation.share.UserMessageBubble
import dev.ipf.whitenoise.android.ui.search.GlobalPersonRow
import dev.ipf.whitenoise.android.ui.settings.CopyablePublicKey
import dev.ipf.whitenoise.android.ui.settings.publicKeyDisplayGroups
import dev.ipf.whitenoise.android.ui.settings.publicKeyShortForm
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Invariant gate for #3565: a person profile shows its public key once, completely and copyably, and every compact
 * public-key label on a person route copies the complete canonical key on its own tap, never a shortened label. The
 * row keeps its own action and its spoken label, and gains a Copy public key action beside it. A tap on the name
 * just above the key, inside the key's touch margin, still belongs to the row.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class PublicKeyCopyPresentationCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clipboard = context.getSystemService(ClipboardManager::class.java)

    /** Starts every case from an empty clipboard. */
    @Before
    fun clearClipboard() = clipboard.setPrimaryClip(ClipData.newPlainText("", ""))

    @Test fun keySubtitleCopiesFromItsOwnTextAndTheRowKeepsItsAction() {
        var rowTaps = 0
        composeRule.setContent {
            Themed {
                PersonRow(
                    title = "Alice",
                    subtitle = SHORT_KEY,
                    avatarSeed = "alice",
                    avatarUrl = null,
                    onClick = { rowTaps += 1 },
                    publicKey = FIRST_KEY,
                    modifier = Modifier.testTag(ROW),
                )
            }
        }
        keyText(ROW).performClick()
        assertEquals(FIRST_KEY, clipText())
        assertEquals(0, rowTaps)
        composeRule.onNodeWithTag(ROW).performTouchInput { click(Offset(width - 8f, height / 2f)) }
        assertEquals(1, rowTaps)
        val row = composeRule.onNodeWithTag(ROW).getUnclippedBoundsInRoot()
        val key = keyText(ROW).getUnclippedBoundsInRoot()
        assertTrue("the key target leaves its row", key.left >= row.left && key.right <= row.right)
        assertTrue("the key target spans the whole row", key.right - key.left < row.right - row.left)
        assertRowKeepsLabelAndActions(ROW, FIRST_KEY, "Alice", SHORT_KEY)
    }

    /** A tap on the name just above the key opens the row and copies nothing. */
    @Test fun aTapBesideTheKeyBelongsToTheRow() {
        var rowTaps = 0
        composeRule.setContent {
            Themed {
                PersonRow(
                    title = "Alice",
                    subtitle = SHORT_KEY,
                    avatarSeed = "alice",
                    avatarUrl = null,
                    onClick = { rowTaps += 1 },
                    publicKey = FIRST_KEY,
                    modifier = Modifier.testTag(ROW),
                )
            }
        }
        tapJustAboveTheKey(ROW)
        assertEquals("", clipText())
        assertEquals(1, rowTaps)
    }

    /** Where the row has no action of its own, a tap in the key's touch margin still copies the key. */
    @Test fun aKeyWithoutARowActionKeepsItsTouchMargin() {
        composeRule.setContent {
            Themed {
                PersonRow(
                    title = "Member",
                    subtitle = SHORT_KEY,
                    avatarSeed = "member",
                    avatarUrl = null,
                    publicKey = FIRST_KEY,
                    modifier = Modifier.testTag(ROW),
                )
            }
        }
        tapJustAboveTheKey(ROW)
        assertEquals(FIRST_KEY, clipText())
    }

    /** Tapping another profile's name in the switcher selects that profile instead of copying its key (#3721). */
    @Test fun profileSwitcherNameTapSelectsTheProfile() {
        val selected = mutableListOf<String>()
        composeRule.setContent {
            Themed {
                ProfileSwitcherSheet(
                    state =
                        AccountSelectorState(
                            accounts =
                                listOf(
                                    AccountSelectorAccountState(ALICE, ALICE_HEX, false, false, isActive = true),
                                    AccountSelectorAccountState(BOB, BOB_HEX, false, false, isActive = false),
                                ),
                            refreshing = false,
                        ),
                    displayName = { if (it == BOB_HEX) "Bob" else "Alice" },
                    shortNpub = { SHORT_KEY },
                    avatarUrl = { null },
                    unreadCountForAccount = { 0uL },
                    onSelectProfile = { selected += it },
                    onAddProfile = {},
                    npub = { if (it == BOB_HEX) SECOND_KEY else FIRST_KEY },
                )
            }
        }
        tapJustAboveTheKey("profile_switcher.profile.$BOB")
        assertEquals("", clipText())
        assertEquals(listOf(BOB), selected)
        keyText("profile_switcher.profile.$BOB").performClick()
        assertEquals(SECOND_KEY, clipText())
        assertEquals(listOf(BOB), selected)
    }

    /** A nameless title keeps its text in the row label; each row's copy action and tap copy that row's own key. */
    @Test fun keyTitlesStayInTheRowLabelAndCopyTheirOwnKeys() {
        var rowTaps = 0
        composeRule.setContent {
            Themed {
                Column {
                    listOf(ROW to FIRST_KEY, SECOND_ROW to SECOND_KEY).forEach { (tag, key) ->
                        PersonRow(
                            title = SHORT_KEY,
                            subtitle = "Member",
                            avatarSeed = tag,
                            avatarUrl = null,
                            onClick = { rowTaps += 1 },
                            publicKey = key,
                            publicKeyInTitle = true,
                            modifier = Modifier.testTag(tag),
                        )
                    }
                }
            }
        }
        assertRowKeepsLabelAndActions(ROW, FIRST_KEY, SHORT_KEY, "Member")
        copyAction(ROW, FIRST_KEY).invoke()
        assertEquals(FIRST_KEY, clipText())
        keyText(SECOND_ROW).performClick()
        assertEquals(SECOND_KEY, clipText())
        assertEquals(0, rowTaps)
    }

    /** A long press on the key reaches the row's long-press action and copies nothing; a short tap only copies. */
    @Test fun aLongPressOnTheKeyIsLeftToTheRow() {
        var taps = 0
        var longPresses = 0
        composeRule.setContent {
            Themed {
                PersonRow(
                    title = "Alice",
                    subtitle = SHORT_KEY,
                    avatarSeed = "alice",
                    avatarUrl = null,
                    onClick = { taps += 1 },
                    onLongClick = { longPresses += 1 },
                    publicKey = FIRST_KEY,
                    modifier = Modifier.testTag(ROW),
                )
            }
        }
        keyText(ROW).performTouchInput { longClick() }
        composeRule.waitForIdle()
        assertEquals("", clipText())
        assertEquals(1, longPresses)
        assertEquals(0, taps)
        keyText(ROW).performClick()
        assertEquals(FIRST_KEY, clipText())
        assertEquals(1, longPresses)
        assertEquals(0, taps)
    }

    /** A shortened or missing key is plain text: no copy action, and a tap on it belongs to the row. */
    @Test fun aNonCanonicalKeyLeavesTheLabelInert() {
        var rowTaps = 0
        composeRule.setContent {
            Themed {
                PersonRow(
                    title = "Alice",
                    subtitle = SHORT_KEY,
                    avatarSeed = "alice",
                    avatarUrl = null,
                    onClick = { rowTaps += 1 },
                    publicKey = SHORT_KEY,
                    modifier = Modifier.testTag(ROW),
                )
            }
        }
        keyText(ROW).performClick()
        assertEquals("", clipText())
        assertEquals(1, rowTaps)
        assertNull(composeRule.onNodeWithTag(ROW).fetchSemanticsNode().customActions())
    }

    /**
     * An existing member's disabled picker row still copies its key title by pointer and by keyboard, and neither ever
     * selects the row.
     */
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aDisabledRowStillCopiesItsKeyTitle() {
        var rowTaps = 0
        composeRule.setContent {
            Themed {
                PersonRow(
                    title = SHORT_KEY,
                    subtitle = "Already in this group",
                    avatarSeed = "member",
                    avatarUrl = null,
                    enabled = false,
                    onClick = { rowTaps += 1 },
                    publicKey = FIRST_KEY,
                    publicKeyInTitle = true,
                    publicKeyCopyEnabled = true,
                    modifier = Modifier.testTag(ROW),
                )
            }
        }
        keyText(ROW).performClick()
        assertEquals(FIRST_KEY, clipText())
        assertEquals(listOf(copyLabel(FIRST_KEY)), copyActionLabels(composeRule.onNodeWithTag(ROW)))
        clearClipboard()
        keyText(ROW).requestFocus()
        keyText(ROW).assertIsFocused()
        keyText(ROW).performKeyInput { pressKey(Key.Enter) }
        assertEquals(FIRST_KEY, clipText())
        clearClipboard()
        keyText(ROW).performKeyInput { pressKey(Key.DirectionCenter) }
        assertEquals(FIRST_KEY, clipText())
        assertEquals(0, rowTaps)
    }

    /**
     * A keyboard-focused key in a disabled row draws a visible focus highlight, so the user can see what Enter copies.
     */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun aKeyboardFocusedKeyIsVisiblyHighlighted() {
        composeRule.setContent {
            Themed {
                PersonRow(
                    title = SHORT_KEY,
                    subtitle = "Already in this group",
                    avatarSeed = "member",
                    avatarUrl = null,
                    enabled = false,
                    onClick = {},
                    publicKey = FIRST_KEY,
                    publicKeyInTitle = true,
                    publicKeyCopyEnabled = true,
                    modifier = Modifier.testTag(ROW),
                )
            }
        }
        val unfocused = keyPixels()
        keyText(ROW).requestFocus()
        composeRule.mainClock.advanceTimeBy(FOCUS_SETTLE_MILLIS)
        val focused = keyPixels()
        assertNotEquals("focusing the key drew no highlight", unfocused, focused)
    }

    /** A key in an enabled row stays out of keyboard focus: the row is the single focus stop for its own action. */
    @Test fun anEnabledRowKeepsTheKeyOutOfKeyboardFocus() {
        composeRule.setContent {
            Themed {
                PersonRow(
                    title = SHORT_KEY,
                    subtitle = "Member",
                    avatarSeed = "member",
                    avatarUrl = null,
                    onClick = {},
                    publicKey = FIRST_KEY,
                    publicKeyInTitle = true,
                    modifier = Modifier.testTag(ROW),
                )
            }
        }
        assertFalse(
            "an enabled row's key must not be its own focus stop",
            keyText(ROW).fetchSemanticsNode().config.contains(SemanticsProperties.Focused),
        )
    }

    /** A row with no action of its own, like the selected-members review, lets the keyboard reach and copy its key. */
    @OptIn(ExperimentalTestApi::class)
    @Test
    fun anActionlessRowLetsTheKeyboardCopyItsKey() {
        composeRule.setContent {
            Themed {
                PersonRow(
                    title = "Member",
                    subtitle = SHORT_KEY,
                    avatarSeed = "member",
                    avatarUrl = null,
                    publicKey = FIRST_KEY,
                    modifier = Modifier.testTag(ROW),
                )
            }
        }
        keyText(ROW).requestFocus()
        keyText(ROW).assertIsFocused()
        keyText(ROW).performKeyInput { pressKey(Key.Enter) }
        assertEquals(FIRST_KEY, clipText())
    }

    /** Global search copies from the short key alone and still opens the profile from the rest of the row. */
    @Test fun globalPersonRowCopiesWithoutOpening() {
        val opened = mutableListOf<String>()
        composeRule.setContent { Themed { GlobalPersonRow(FIRST_KEY) { opened += it } } }
        val tag = "global.person.$FIRST_KEY"
        keyText(tag).performClick()
        assertEquals(FIRST_KEY, clipText())
        assertEquals(emptyList<String>(), opened)
        composeRule.onNode(hasText(context.getString(R.string.chat_list_search_open_profile)), true).performClick()
        assertEquals(listOf(FIRST_KEY), opened)
        assertTrue(copyActionLabels(composeRule.onNodeWithTag(tag)).contains(copyLabel(FIRST_KEY)))
    }

    /** A nameless shared-user card keeps the key in its spoken label, copies it, and still opens the profile. */
    @Test fun namelessSharedUserCardKeepsItsKeyInTheLabel() {
        var opens = 0
        composeRule.setContent {
            Themed { UserMessageBubble(SharedUser(FIRST_KEY, null), onOpen = { opens += 1 }, Modifier.testTag(ROW)) }
        }
        assertRowKeepsLabelAndActions(ROW, FIRST_KEY, "npub1qqqq", context.getString(R.string.share_user_view))
        keyText(ROW).performClick()
        assertEquals(FIRST_KEY, clipText())
        assertEquals(0, opens)
        composeRule.onNode(hasText(context.getString(R.string.share_user_view)), true).performClick()
        assertEquals(1, opens)
    }

    /** The profile key starts short, and one tap copies it and expands every grouped character inside the button. */
    @Test fun profileKeyExpandsTheWholeKeyInsideOneCopyButtonOnCopy() {
        var copies = 0
        composeRule.setContent {
            Themed {
                CopyablePublicKey(
                    npub = FIRST_KEY,
                    copied = false,
                    onCopy = { copies += 1 },
                    modifier = Modifier.width(280.dp),
                    targetTestTag = ROW,
                    textTestTag = KEY_TEXT,
                )
            }
        }
        assertEquals(
            publicKeyShortForm(FIRST_KEY),
            composeRule.onNodeWithTag(KEY_TEXT, true).fetchSemanticsNode().spoken(),
        )
        assertEquals(FIRST_KEY, composeRule.onNodeWithTag(ROW).fetchSemanticsNode().spoken())
        composeRule.onNodeWithTag(ROW).performClick()
        assertEquals(1, copies)
        val target = composeRule.onNodeWithTag(ROW).getUnclippedBoundsInRoot()
        val text = composeRule.onNodeWithTag(KEY_TEXT, true).getUnclippedBoundsInRoot()
        assertTrue("target shorter than 48 dp", target.bottom - target.top >= 48.dp)
        assertTrue("key text escapes its target", text.top >= target.top && text.bottom <= target.bottom)
        assertEquals(
            publicKeyDisplayGroups(FIRST_KEY).joinToString(" "),
            composeRule.onNodeWithTag(KEY_TEXT, true).fetchSemanticsNode().spoken(),
        )
        assertEquals(FIRST_KEY, composeRule.onNodeWithTag(ROW).fetchSemanticsNode().spoken())
    }

    /** An unresolved reference is shown but never offered for copy. */
    @Test fun fullKeyBlockNeverCopiesAnUnresolvedReference() {
        var copies = 0
        composeRule.setContent { Themed { CopyablePublicKey(UNRESOLVED, false, { copies += 1 }, targetTestTag = ROW) } }
        val node = composeRule.onNodeWithTag(ROW).fetchSemanticsNode()
        assertNull(node.config.getOrNull(SemanticsActions.OnClick))
        assertEquals(UNRESOLVED, node.spoken())
        composeRule.onNodeWithTag(ROW).performClick()
        assertEquals(0, copies)
    }

    /** Only a complete npub is copyable; shortened, grouped, raw-hex and blank values never are. */
    @Test fun onlyACompleteNpubIsCopyable() {
        assertTrue(isCanonicalNpub(FIRST_KEY))
        assertFalse(isCanonicalNpub(SHORT_KEY))
        assertFalse(isCanonicalNpub(FIRST_KEY.chunked(5).joinToString(" ")))
        assertFalse(isCanonicalNpub("ab".repeat(32)))
        assertFalse(isCanonicalNpub(FIRST_KEY.dropLast(1) + "b"))
        assertFalse("a broken checksum", isCanonicalNpub(FIRST_KEY.dropLast(1) + "q"))
        assertFalse("nonzero padding bits", isCanonicalNpub(NONZERO_PADDING))
        assertFalse("a shape-only key", isCanonicalNpub("npub1" + "q".repeat(58)))
        assertFalse(isCanonicalNpub(""))
    }

    /** Only this key's own abbreviation counts as the key fallback; a human name starting with npub1 stays a name. */
    @Test fun onlyThisKeysAbbreviationIsTheKeyFallback() {
        val npub = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
        assertTrue(abbreviatesPublicKey("npub14242424...4qamrcaj", npub))
        assertTrue(abbreviatesPublicKey("npub1424242…qamrcaj", npub))
        assertTrue(abbreviatesPublicKey(npub, npub))
        assertFalse(abbreviatesPublicKey("npub1fan club", npub))
        assertFalse(abbreviatesPublicKey("npub1424242…zzzzzz", npub))
        assertFalse(abbreviatesPublicKey("npub14242424...4qamrcaj", FIRST_KEY))
        assertFalse(abbreviatesPublicKey("Alice", npub))
    }

    /**
     * A picker candidate titled by its own key copies from the title and drops the duplicate key subtitle, even when a
     * key subtitle would otherwise show; a named candidate keeps its key subtitle, and a label-only row copies nothing.
     */
    @Test fun pickerKeyTitleIsCopyableWhateverTheSubtitle() {
        val keyTitle = IdentityFormatter.short(FIRST_KEY, prefix = 10, suffix = 8)
        assertEquals(CandidateKeyPlacement(FIRST_KEY, true, false), candidateKeyPlacement(keyTitle, FIRST_KEY, true))
        assertEquals(CandidateKeyPlacement(FIRST_KEY, true, false), candidateKeyPlacement(keyTitle, FIRST_KEY, false))
        assertEquals(CandidateKeyPlacement(FIRST_KEY, false, true), candidateKeyPlacement("Alice", FIRST_KEY, true))
        assertEquals(CandidateKeyPlacement(null, false, false), candidateKeyPlacement("Alice", FIRST_KEY, false))
    }

    /**
     * Supplement: each route call site without a behavior test of its own still hands its canonical key to the shared
     * presentation. The other routes are owned by this class's row tests, `PersonProfileRouteTest`,
     * `SettingsHomeBehaviorTest` and `GroupMemberKeyCopyTest`.
     */
    @Test fun routeCallSitesPassTheirCanonicalKey() {
        CALL_SITES.forEach { (path, call) ->
            assertTrue("$path no longer passes its key: $call", Regex(call).containsMatchIn(source(path)))
        }
    }

    /** Already-expanded keys never replay the fade, and expanding starts dimmed on Frame 0 without flicker. */
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test
    fun publicKeyExpansionSkipsInitialReplayAndAvoidsFlickerOnExpand() {
        val expanded = mutableStateOf(true)
        val animations = mutableStateOf(true)
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            CompositionLocalProvider(LocalSystemAnimationsEnabled provides animations.value) {
                Box(Modifier.size(20.dp).background(Color.Black).testTag("key_alpha_host")) {
                    Box(Modifier.size(20.dp).animatePublicKeyExpansion(expanded.value).background(Color.Red))
                }
            }
        }
        composeRule.mainClock.advanceTimeByFrame()
        val initialRed =
            composeRule
                .onNodeWithTag("key_alpha_host")
                .captureToImage()
                .toPixelMap()[10, 10]
                .red
        assertTrue("initial expanded mount must not dim: $initialRed", initialRed >= 0.98f)
        composeRule.runOnUiThread {
            expanded.value = false
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeBy(200)
        composeRule.runOnUiThread {
            expanded.value = true
            Snapshot.sendApplyNotifications()
        }
        composeRule.mainClock.advanceTimeByFrame()
        val firstExpandRed =
            composeRule
                .onNodeWithTag("key_alpha_host")
                .captureToImage()
                .toPixelMap()[10, 10]
                .red
        assertTrue("first expanded frame must start dimmed without 1.0 flash: $firstExpandRed", firstExpandRed < 0.8f)
        composeRule.mainClock.advanceTimeBy(250)
        val settledRed =
            composeRule
                .onNodeWithTag("key_alpha_host")
                .captureToImage()
                .toPixelMap()[10, 10]
                .red
        assertTrue("expanded key reaches full opacity: $settledRed", settledRed >= 0.98f)
    }

    /** Theme and surface for each case. */
    @Suppress("FunctionNaming")
    @Composable
    private fun Themed(content: @Composable () -> Unit) {
        WhiteNoiseTheme { Surface { content() } }
    }

    /**
     * The row's merged label keeps [labels], its own click action and a Copy public key action whose label carries
     * the full [npub], while the short label stays the row's spoken text.
     */
    private fun assertRowKeepsLabelAndActions(
        tag: String,
        npub: String,
        vararg labels: String,
    ) {
        val row = composeRule.onNodeWithTag(tag)
        val spoken = row.fetchSemanticsNode().spoken()
        labels.forEach { assertTrue("row label lost '$it': $spoken", spoken.contains(it)) }
        val ownAction = row.fetchSemanticsNode().config.getOrNull(SemanticsActions.OnClick)
        assertTrue("row lost its own action", ownAction != null)
        val copyLabels = copyActionLabels(row)
        assertTrue("row has no Copy public key action: $copyLabels", copyLabels.contains(copyLabel(npub)))
        assertTrue("the copy action does not speak the full key", copyLabels.single().contains(npub))
        assertFalse("the row label speaks the full key", spoken.contains(npub))
    }

    /** Every pixel of the key text in the row, row-major, for before/after comparisons. */
    private fun keyPixels(): List<Color> {
        val map = keyText(ROW).captureToImage().toPixelMap()
        return List(map.width * map.height) { map[it % map.width, it / map.width] }
    }

    /** Taps the row tagged [tag] on its name, just above the key text, inside the key's minimum touch margin. */
    private fun tapJustAboveTheKey(tag: String) {
        val row = composeRule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        val key = keyText(tag).getUnclippedBoundsInRoot()
        assertTrue(
            "the tap must land inside the key's touch margin",
            (MIN_TOUCH_TARGET - (key.bottom - key.top)) / 2 > ABOVE_THE_KEY,
        )
        val x = (key.left + key.right) / 2 - row.left
        val y = key.top - ABOVE_THE_KEY - row.top
        composeRule.onNodeWithTag(tag).performTouchInput { click(Offset(x.toPx(), y.toPx())) }
        composeRule.waitForIdle()
    }

    /** The unmerged key text inside the node tagged [tag]. */
    private fun keyText(tag: String): SemanticsNodeInteraction =
        composeRule.onNode(hasText("npub1", substring = true) and hasAnyAncestor(hasTestTag(tag)), true)

    /** The Copy public key custom action merged into the row tagged [tag]. */
    private fun copyAction(
        tag: String,
        npub: String,
    ): () -> Unit {
        val action =
            composeRule
                .onNodeWithTag(tag)
                .fetchSemanticsNode()
                .customActions()
                ?.single { it.label == copyLabel(npub) }
        return { composeRule.runOnIdle { action!!.action() } }
    }

    /** Labels of a node's merged custom actions. */
    private fun copyActionLabels(node: SemanticsNodeInteraction): List<String> =
        node
            .fetchSemanticsNode()
            .customActions()
            ?.map { it.label }
            .orEmpty()

    /** Merged custom actions of a node. */
    private fun SemanticsNode.customActions() = config.getOrNull(SemanticsActions.CustomActions)

    /** Merged visible text and descriptions of a node. */
    private fun SemanticsNode.spoken(): String {
        val texts = config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ") { it.text }
        val descriptions = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().joinToString(" ")
        return "$texts $descriptions".trim()
    }

    /** Current primary clip text. */
    private fun clipText(): String? =
        clipboard.primaryClip
            ?.getItemAt(0)
            ?.text
            ?.toString()

    /** Localized Copy public key action label carrying the full [npub]. */
    private fun copyLabel(npub: String): String = context.getString(R.string.public_key_copy_action_with_value, npub)

    /** One main source file by its path below the app package. */
    private fun source(path: String): String =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android/$path"),
            File("app/src/main/java/dev/ipf/whitenoise/android/$path"),
        ).firstOrNull(File::exists)?.motionOwnerSource() ?: error("Missing $path")

    private companion object {
        const val FOCUS_SETTLE_MILLIS = 500L
        const val ALICE = "alice-account"
        const val BOB = "bob-account"
        const val ALICE_HEX = "a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1a1"
        const val BOB_HEX = "b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0"
        val MIN_TOUCH_TARGET = 48.dp
        val ABOVE_THE_KEY = 4.dp
        const val FIRST_KEY = "npub1qqqqqqqqqqqqqqqqqqqqqppppppppqqqqqqqqqqqqqqqqqqqqqqqkrvh2t"
        const val SECOND_KEY = "npub1qqqqqqqqqqqqqqqqqqqqqzzzzzzzzqqqqqqqqqqqqqqqqqqqqqqqrx4cs5"
        const val SHORT_KEY = "npub1qqqqqqqqqq...qqqqqqqq"
        const val UNRESOLVED = "npub1unresolvedprofile"

        /** Checksum-valid, but its last data group sets padding bits, so it decodes to no key. */
        const val NONZERO_PADDING = "npub180cvv07tjdrrgpa0j7j7tmnyl2yr6yr7l8j4s3evf6u64th6gkw3eyr0ng"
        const val ROW = "row"
        const val SECOND_ROW = "second_row"
        const val KEY_TEXT = "key_text"

        /** Each classified route and the call that hands the shared presentation its canonical key. */
        val CALL_SITES =
            listOf(
                "ui/group/GroupDetailsHeader.kt" to """CopyablePublicKey\(\s*npub = copyValue,""",
                "ui/account/ProfileSwitcherSheet.kt" to
                    """PublicKeyCopyText\(\s*shortNpub\(account\.accountIdHex\),\s*npub\(account\.accountIdHex\)""",
                "ui/conversation/share/UserShare.kt" to
                    """UserShareIdentity\(title, shortened, resolvedName, user\.npub\)""",
                "ui/group/GroupMemberRoster.kt" to """publicKey = profileNpub\.takeIf \{ titleIsKey \}""",
                "ui/chats/newchat/ContactPickerScreen.kt" to
                    """enabled = !busy && !alreadyMember,[\s\S]*?publicKeyCopyEnabled = !busy,""",
                "ui/chats/newchat/SelectedMembersComponents.kt" to """publicKey = memberNpub,""",
                "ui/chats/newchat/ContactPickerScreen.kt" to
                    """candidateKeyPlacement\(candidate\.displayName, candidateNpub, subtitleIsKey\)""",
            )
    }
}
