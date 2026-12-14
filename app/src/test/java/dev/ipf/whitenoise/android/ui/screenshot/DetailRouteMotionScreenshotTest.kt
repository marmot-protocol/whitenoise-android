package dev.ipf.whitenoise.android.ui.screenshot

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotMutableState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.printToString
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import com.github.takahirom.roborazzi.captureRoboImage
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import dev.ipf.marmotkit.AttachmentHistoryCursor
import dev.ipf.marmotkit.AttachmentHistoryVersion
import dev.ipf.marmotkit.AttachmentLocalAssetFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.AttachmentRoleFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaLocatorFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.TimelineMessageChangeFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.marmotkit.TimelineUpdateTriggerFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.MessageAttachments
import dev.ipf.whitenoise.android.notifications.NotificationChannels
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.StateRecords
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.awaitConversationCondition
import dev.ipf.whitenoise.android.state.localAssetFixture
import dev.ipf.whitenoise.android.ui.conversation.ConversationScreen
import dev.ipf.whitenoise.android.ui.mdAutolink
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.medialibrary.GroupAttachmentFixture
import dev.ipf.whitenoise.android.ui.profile.ProfileSheet
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture.GROUP_HEX
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture.PEER_HEX
import dev.ipf.whitenoise.android.ui.screenshot.ShotsDetailsFixture.PEER_NPUB
import dev.ipf.whitenoise.android.ui.settings.SETTINGS_CARD_MORPH_MILLIS
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ErrorCollector
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/** Actual caller navigation: no substitute route or screen, no protocol mutations. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
// Shared native fixture and golden identity bind this route scenario catalog.
@Suppress("LargeClass")
class DetailRouteMotionScreenshotTest : ShotsComposeV2Test() {
    @get:Rule val visualErrors = ErrorCollector()

    private val rule get() = composeRule
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val transitionSources = mutableMapOf<String, Bitmap>()
    private val captureFrames = System.getenv("ANIMATION_CAPTURE_FRAMES") == "1"
    private var activeController: ConversationController? = null
    private var routeBackground: Int? = null
    private var morphBackplate: Int? = null

    private fun fixtureMembers(longRoster: Boolean): List<AppGroupMemberRecordFfi> =
        ShotsDetailsFixture.groupMembers() +
            if (longRoster) {
                (16..63).map { ShotsDetailsFixture.member(it.toString(16).padStart(64, '0')) }
            } else {
                emptyList()
            }

    private fun detailController(
        state: WhiteNoiseAppState,
        group: AppGroupRecordFfi,
        members: GroupMemberSnapshot,
        fixtureMembers: List<AppGroupMemberRecordFfi>,
    ): ConversationController =
        ConversationController(
            state,
            initialGroup = group,
            initialMemberSnapshot = members,
            groupRosterReader = { _, _ -> ShotsDetailsFixture.roster(group, fixtureMembers) },
        )

    @After fun closeController() {
        activeController?.onCleared()
    }

    /** Profile sheet route motion into its notification scope on the light theme. */
    @Test fun profileLight() = capture("profile_light", profile = true)

    /** Profile sheet route motion into its notification scope on the AMOLED theme. */
    @Test fun profileAmoled() = capture("profile_amoled", profile = true, dark = true, amoled = true)

    /** RTL at double font scale mirrors the exposed backplate edge; only the first source frame has a golden. */
    @Test fun profileLargeRtl() = capture("profile_large_rtl", profile = true, dark = true, amoled = true, rtl = true)

    /** Conversation route motion between details and its notification settings on the light theme. */
    @Test fun conversationLight() = capture("conversation_light")

    /** Conversation route motion between details and its notification settings on the AMOLED theme. */
    @Test fun conversationAmoled() = capture("conversation_amoled", dark = true, amoled = true)

    /** RTL at double font scale mirrors the exposed backplate edge; asserted without goldens. */
    @Test fun conversationLargeRtl() = capture("conversation_large_rtl", dark = true, amoled = true, rtl = true)

    /** The real protected Members route shares the same measured host as other details children. */
    @Test fun membersAmoled() = capture("members_amoled", dark = true, amoled = true, membersRoute = true)

    @Test fun conversationInterruptedAmoled() {
        capture("conversation_amoled", dark = true, amoled = true, interruptEntry = true)
    }

    /** The composer unfolds into composer settings and Back folds them into it, on the AMOLED theme. */
    @Test fun composerAmoled() = captureComposer("composer_amoled", dark = true, amoled = true)

    /** Actual Details children, each opened and closed three times through production controls. */
    @Test fun sharedContentCategoriesAmoled() {
        assumeTrue(captureFrames)
        capture("shared", dark = true, amoled = true, sharedContent = true)
    }

    /** Populated cards use the live timeline projection and the actual category destinations. */
    @Test fun populatedSharedContentCategoriesAmoled() {
        assumeTrue(captureFrames)
        capture("shared_populated", dark = true, amoled = true, sharedContent = true, populatedSharedContent = true)
    }

    /** Long protected roster returns to the retained overview geometry in three real cycles. */
    @Test fun longMembersRetainedScrollAmoled() {
        assumeTrue(captureFrames)
        capture("members_long_amoled", dark = true, amoled = true, membersRoute = true, longRoster = true)
    }

    /** The composer settings card morph on the light theme. */
    @Test fun composerLight() = captureComposer("composer_light")

    private fun opensDetails() =
        SemanticsMatcher("opens details") {
            it.config.getOrNull(SemanticsActions.OnClick)?.label == app.getString(R.string.details)
        }

    // One route matrix keeps capture clocks and causal privacy assertions together.

    /**
     * Drives the real route from its source to the notification destination and back, capturing the first, mid and
     * settled frames of each transition. It ends by showing the app lock mid-flight and asserting the route goes away.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod", "ReturnCount")
    @OptIn(ExperimentalMaterial3Api::class)
    private fun capture(
        name: String,
        profile: Boolean = false,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        composer: Boolean = false,
        membersRoute: Boolean = false,
        sharedContent: Boolean = false,
        populatedSharedContent: Boolean = false,
        longRoster: Boolean = false,
        interruptEntry: Boolean = false,
    ) {
        if (!profile) NotificationChannels.ensureChannels(app)
        val robinProfile = ShotsFixtures.userProfile("Robin")
        val state =
            ShotsDetailsFixture.appState(
                context = app,
                profileHex = PEER_HEX,
                profile = robinProfile,
                runtime = if (sharedContent) unavailableAttachmentRuntime(populatedSharedContent) else null,
            )
        val group = ShotsDetailsFixture.group(admin = true, blobBaseUrl = "https://media.example.com")
        val fixtureMembers = fixtureMembers(longRoster)
        val members = GroupMemberSnapshot(fixtureMembers)
        val controller = detailController(state, group, members, fixtureMembers)
        // Group management requires the authoritative roster, not the cached opening snapshot.
        if (membersRoute) runBlocking { controller.retryMembers() }
        activeController = controller
        if (sharedContent) {
            // Links are offered only for URLs in the retained timeline, never an empty history.
            val url = "https://example.com/motion-fixture"
            val record =
                StateRecords.timelineRecord(
                    messageIdHex = "44".repeat(32),
                    sourceMessageIdHex = "44".repeat(32),
                    groupIdHex = group.groupIdHex,
                    direction = "received",
                    sender = PEER_HEX,
                    plaintext = url,
                    contentTokens = mdDoc(mdParagraph(mdAutolink(url))).copy(blankLinesBefore = byteArrayOf(0)),
                    timelineAt = 1uL,
                    receivedAt = 1uL,
                    media =
                        if (populatedSharedContent) {
                            MessageAttachments.acceptedOutcomes(sharedAttachments())
                        } else {
                            emptyList()
                        },
                    reactions = TimelineReactionSummaryFfi(emptyList(), emptyList()),
                )
            rule.runOnUiThread {
                // Use the same projection/index/publication path as a live received message.
                controller.testApplyLiveTimelineChanges(
                    listOf(TimelineMessageChangeFfi.Upsert(TimelineUpdateTriggerFfi.NEW_MESSAGE, record)),
                )
            }
        }
        controller.markAuthoritativeTimelinePublishedForTest()
        val chat = ChatListItem(group, null, null, fixtureMembers.size, members)
        state.presentDiscoveredProfile(PEER_NPUB, robinProfile)
        rule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (rtl) 2f else 1f, rtl = rtl) {
                val background = MaterialTheme.colorScheme.background.toArgb()
                val backplate = MaterialTheme.colorScheme.surfaceContainerLow.toArgb()
                SideEffect {
                    routeBackground = background
                    morphBackplate = backplate
                }
                if (profile) {
                    ProfileSheet(state, PEER_NPUB, { _, _ -> }, {}, {})
                } else {
                    // Native press ripples use Android time independently of the Compose route clock.
                    CompositionLocalProvider(LocalRippleConfiguration provides null) {
                        ConversationScreen(state, chat, controller, {})
                    }
                }
            }
        }
        rule.waitForIdle()
        if (composer) return captureComposerRoute(name)
        if (interruptEntry) return captureInterruptedEntry(name)
        if (sharedContent) return captureSharedContentCategories(populatedSharedContent)
        var retainedMemberBounds: Rect? = null
        repeat(if (captureFrames || profile) 3 else 1) { cycle ->
            val name = if (captureFrames) "${name}_cycle_$cycle" else name
            if (!profile && (!longRoster || cycle == 0)) {
                captureSource("${name}_entry", profile)
                rule.mainClock.autoAdvance = false
                rule.onNode(opensDetails()).performClick()
                rule.mainClock.advanceTimeByFrame()
                captureTransition("${name}_entry", profile)
                rule.mainClock.autoAdvance = true
            }
            val action =
                when {
                    profile -> rule.onNodeWithTag("person_profile.contact_settings")
                    membersRoute -> rule.onNodeWithTag("chat_info.all_members")
                    else -> rule.onNodeWithTag("chat_info.chat_settings")
                }
            rule.mainClock.autoAdvance = true
            action.performScrollTo()
            if (longRoster) {
                // ScrollTo only reveals the action; it need not move the overview name behind the bar.
                // Establish the collapsed header through the real scroll owner before measuring it.
                repeat(12) {
                    if (rule
                            .onAllNodesWithTag(
                                "chat_info.header_identity",
                                useUnmergedTree = true,
                            ).fetchSemanticsNodes()
                            .isEmpty()
                    ) {
                        rule
                            .onNodeWithTag("chat_info.list")
                            .performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(0f, 48f) }
                        rule.waitForIdle()
                    }
                }
                action.assertIsDisplayed()
                rule.onNodeWithTag("chat_info.header_identity", useUnmergedTree = true).assertIsDisplayed()
            }
            val retainedActionBounds = action.fetchSemanticsNode().boundsInRoot
            val retainedHeaderBounds =
                if (longRoster) {
                    rule
                        .onNodeWithTag(
                            "chat_info.header_identity",
                            useUnmergedTree = true,
                        ).fetchSemanticsNode()
                        .boundsInRoot
                } else {
                    null
                }
            captureSource(name, profile)
            rule.mainClock.autoAdvance = false
            val preparationLogOffset = ShadowLog.getLogsForTag("ConversationSettings").size
            val rowsPublished = CategoryRowsPublication()
            try {
                action.performClick()
                rule.mainClock.advanceTimeByFrame()
            } finally {
                rowsPublished.close()
            }
            captureTransition(name, profile)
            if (!profile) {
                val destination = rule.onRoot().captureToImage().asAndroidBitmap()
                assertFalse(
                    "Notification destination must replace the group details pixels",
                    destination.sameAs(transitionSources.getValue(name)),
                )
            }
            val destinationTitle =
                app.getString(
                    when {
                        profile -> R.string.profile_contact_settings_title
                        membersRoute -> R.string.members
                        else -> R.string.chat_settings_section
                    },
                )
            if (membersRoute) {
                rule
                    .onNode(
                        hasText(destinationTitle) and SemanticsMatcher.expectValue(SemanticsProperties.Heading, Unit),
                        useUnmergedTree = true,
                    ).assertExists()
            } else {
                rule.onNodeWithText(destinationTitle).assertExists()
            }
            if (longRoster) {
                // Exercise the real retained Members ScrollState, including a bottom-clipped roster.
                rule.mainClock.autoAdvance = true
                val retainedMember = rule.onNodeWithTag("chat_info.member.${fixtureMembers.last().memberIdHex}")
                retainedMemberBounds?.let { bounds ->
                    assertEquals(
                        "Members child must restore its retained scroll",
                        bounds,
                        retainedMember.fetchSemanticsNode().boundsInRoot,
                    )
                }
                // The roster is lazy: the last card is composed only once the list scrolls to it.
                rule
                    .onNodeWithTag("chat_info.members_list")
                    .performScrollToKey(fixtureMembers.last().memberIdHex)
                retainedMember.assertIsDisplayed()
                retainedMemberBounds = retainedMember.fetchSemanticsNode().boundsInRoot
                rule.mainClock.autoAdvance = false
            }
            // Back is routed by the production child, not by a test-only target setter.
            captureSource("${name}_back", profile)
            rule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
            rule.mainClock.advanceTimeByFrame()
            captureTransition("${name}_back", profile)
            action.assertIsDisplayed()
            if (longRoster) {
                assertEquals(
                    "Overview scroll must survive protected Members return",
                    retainedActionBounds,
                    action.fetchSemanticsNode().boundsInRoot,
                )
                assertEquals(
                    "Overview header must retain its collapsed geometry",
                    retainedHeaderBounds,
                    rule
                        .onNodeWithTag(
                            "chat_info.header_identity",
                            useUnmergedTree = true,
                        ).fetchSemanticsNode()
                        .boundsInRoot,
                )
            }
            if (!profile && (!longRoster || cycle == 2)) {
                captureSource("${name}_entry_back", profile)
                rule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
                rule.mainClock.advanceTimeByFrame()
                captureTransition("${name}_entry_back", profile)
                // The closing cards cover the chat and hold back taps until they have folded away.
                rule.mainClock.advanceTimeBy(SETTINGS_CARD_MORPH_MILLIS.toLong())
                try {
                    rule.onNode(opensDetails()).assertExists()
                } catch (failure: AssertionError) {
                    File("build/detail-route-motion").mkdirs()
                    File(
                        "build/detail-route-motion/${name}_return_semantics.txt",
                    ).writeText(rule.onRoot(useUnmergedTree = true).printToString())
                    throw failure
                }
            }
        }
        val action =
            when {
                profile -> rule.onNodeWithTag("person_profile.contact_settings")
                membersRoute -> rule.onNodeWithTag("chat_info.all_members")
                else -> rule.onNodeWithTag("chat_info.chat_settings")
            }
        val destinationTitle =
            app.getString(
                when {
                    profile -> R.string.profile_contact_settings_title
                    membersRoute -> R.string.members
                    else -> R.string.chat_settings_section
                },
            )
        if (!profile) {
            rule.onNode(opensDetails()).performClick()
            rule.mainClock.advanceTimeBy(240)
            // Scrolling is setup; pause again before the next timed navigation/lock assertion.
            rule.mainClock.autoAdvance = true
            action.performScrollTo()
            rule.mainClock.autoAdvance = false
        }
        action.performClick()
        rule.mainClock.advanceTimeByFrame()
        val protectedDestination = rule.onNodeWithText(destinationTitle, useUnmergedTree = profile)
        // A container entry from the tapped row (contour or borderless) holds its child until it settles.
        // Lock removal below must hold for either presentation phase.
        if (profile) protectedDestination.assertExists() else protectedDestination.assertDoesNotExist()
        // Real observable lock state removes the protected route immediately, even mid-flight.
        rule.runOnIdle {
            state.appLock.javaClass
                .getDeclaredMethod("setScreenVisible", Boolean::class.javaPrimitiveType!!)
                .apply { isAccessible = true }
                .invoke(state.appLock, true)
        }
        rule.mainClock.advanceTimeByFrame()
        protectedDestination.assertDoesNotExist()
    }

    private fun captureSharedContentCategories(populated: Boolean) {
        rule.onNode(opensDetails()).performClick()
        rule.waitForIdle()
        val categories = if (populated) listOf("Media", "Documents", "Voice", "Links") else listOf("Links")
        rule.waitUntil(timeoutMillis = 5_000) {
            rule.onAllNodes(hasTestTag("chat_info.shared_media")).fetchSemanticsNodes().size == 1
        }
        repeat(3) { cycle ->
            rule.mainClock.autoAdvance = true
            val action = rule.onNodeWithTag("chat_info.shared_media").performScrollTo()
            val sourceBounds = action.fetchSemanticsNode().boundsInRoot
            val name = "shared_${if (populated) "populated_" else ""}cycle_$cycle"
            captureSource(name, profile = false)
            rule.mainClock.autoAdvance = false
            action.performClick()
            rule.mainClock.advanceTimeByFrame()
            captureTransition(name, profile = false)
            rule.mainClock.autoAdvance = true
            categories.forEach { category ->
                if (categories.size > 1) rule.onNodeWithTag("shared.category.$category").performClick()
                rule.onNodeWithTag("shared.destination.$category").assertIsDisplayed()
                if (populated) {
                    when (category) {
                        "Media" -> rule.onNodeWithTag("shared.media.grid").assertIsDisplayed()
                        "Documents" -> rule.onNodeWithText("trail-notes.pdf").assertIsDisplayed()
                        "Voice" -> rule.onNodeWithTag("shared.message.${"44".repeat(32)}#2").assertExists()
                        "Links" ->
                            rule
                                .onNodeWithText("https://example.com/motion-fixture", substring = true)
                                .assertExists()
                    }
                }
            }
            rule.mainClock.autoAdvance = false
            captureSource("${name}_back", profile = false)
            rule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
            rule.mainClock.advanceTimeByFrame()
            captureTransition("${name}_back", profile = false)
            action.assertIsDisplayed()
            assertEquals(sourceBounds, action.fetchSemanticsNode().boundsInRoot)
        }
        rule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
        rule.mainClock.advanceTimeBy(SETTINGS_CARD_MORPH_MILLIS.toLong() + 32L)
        rule.onNode(opensDetails(), useUnmergedTree = true).assertExists()
    }

    private fun captureComposer(
        name: String,
        dark: Boolean = false,
        amoled: Boolean = false,
    ) = capture(name, dark = dark, amoled = amoled, composer = true)

    private fun captureComposerRoute(name: String) {
        val customize = app.getString(R.string.composer_customize)
        // Several composer controls carry the customize action; the first one opens the same route.
        val composer =
            rule
                .onAllNodes(
                    SemanticsMatcher("customizes the composer") { node ->
                        node.config
                            .getOrNull(SemanticsActions.CustomActions)
                            .orEmpty()
                            .any { it.label == customize }
                    },
                    useUnmergedTree = true,
                ).onFirst()
        repeat(if (captureFrames) 3 else 1) { cycle ->
            val name = if (captureFrames) "${name}_cycle_$cycle" else name
            captureSource("${name}_entry", profile = false)
            rule.mainClock.autoAdvance = false
            val action =
                composer.fetchSemanticsNode().config[SemanticsActions.CustomActions].first { it.label == customize }
            // Publish the state write the way input dispatch does, so the next frame composes the route.
            rule.runOnUiThread {
                action.action()
                Snapshot.sendApplyNotifications()
            }
            rule.mainClock.advanceTimeByFrame()
            captureTransition("${name}_entry", profile = false)
            captureSource("${name}_entry_back", profile = false)
            rule.onNodeWithContentDescription(app.getString(R.string.back)).performClick()
            rule.mainClock.autoAdvance = false
            rule.mainClock.advanceTimeByFrame()
            captureTransition("${name}_entry_back", profile = false)
            rule.mainClock.autoAdvance = true
            composer.assertExists()
        }
    }

    /** Wait for real platform preparation without advancing the measured animation. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun awaitNotificationCategories(
        logOffset: Int,
        rowsPublished: CategoryRowsPublication,
    ) {
        val animationOrigin = rule.mainClock.currentTime

        /** Returns the log lines since [logOffset] that mark the end of category preparation. */
        fun terminalRecords() =
            ShadowLog
                .getLogsForTag("ConversationSettings")
                .drop(logOffset)
                .map { it.msg }
                .filter { "stage=prepare_total " in it }
        try {
            awaitConversationCondition(timeoutMs = 5_000) {
                rule.runOnUiThread { rule.mainClock.scheduler.runCurrent() }
                rule.waitForIdle()
                terminalRecords().isNotEmpty()
            }
        } catch (failure: AssertionError) {
            val trace =
                ShadowLog.getLogsForTag("ConversationSettings").drop(logOffset).joinToString("\n") { item ->
                    item.msg + (item.throwable?.stackTraceToString()?.let { "\n$it" } ?: "")
                }
            throw AssertionError("category preparation did not finish:\n$trace", failure)
        }
        assertEquals(
            "platform readiness keeps the measured animation origin",
            animationOrigin,
            rule.mainClock.currentTime,
        )
        val records = terminalRecords()
        val diagnostics =
            ShadowLog.getLogsForTag("ConversationSettings").drop(logOffset).joinToString("\n") { item ->
                item.msg + (item.throwable?.stackTraceToString()?.let { "\n$it" } ?: "")
            }
        assertTrue("category preparation must succeed:\n$diagnostics", records.all { "outcome=ok" in it })
        // prepare_total is logged on the worker before it posts the main continuation that assigns the rows, so the
        // post can land after one idle pass. Pump without advancing the clock until the rows are applied; the single
        // frame below then recomposes them in place of the placeholder.
        awaitConversationCondition(timeoutMs = 5_000) {
            rule.runOnUiThread { rule.mainClock.scheduler.runCurrent() }
            rule.waitForIdle()
            rowsPublished.isPublished
        }
        rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithText(app.getString(R.string.notification_categories_loading)).assertDoesNotExist()
        rule
            .onNodeWithText(
                app.getString(R.string.notification_channel_mentions),
                useUnmergedTree = true,
            ).assertExists()
    }

    private class CategoryRowsPublication : AutoCloseable {
        private val published = AtomicBoolean(false)
        private val observer =
            Snapshot.registerApplyObserver { changed, _ ->
                val rows = changed.any { state -> (state as? SnapshotMutableState<*>)?.value.isPreparedCategoryList() }
                if (rows) published.set(true)
            }

        val isPublished: Boolean get() = published.get()

        override fun close() = observer.dispose()

        private fun Any?.isPreparedCategoryList(): Boolean {
            val first = (this as? List<*>)?.firstOrNull() ?: return false
            return first.javaClass.simpleName == "PreparedNotificationCategorySetting"
        }
    }

    /** Back while the composer is still unfolding folds the half-grown details cards back into it. */
    private fun captureInterruptedEntry(name: String) {
        val back = "${name}_interrupted_entry_back"
        rule.mainClock.autoAdvance = false
        rule.onNode(opensDetails()).performClick()
        rule.mainClock.advanceTimeBy(SETTINGS_CARD_MORPH_MILLIS / 3L)
        captureSource(back, profile = false)
        Espresso.pressBack()
        rule.mainClock.advanceTimeByFrame()
        captureTransition(back, profile = false)
        rule.mainClock.advanceTimeBy(SETTINGS_CARD_MORPH_MILLIS.toLong())
        rule.mainClock.autoAdvance = true
        rule.onNode(opensDetails()).assertExists()
        rule.onNodeWithText(app.getString(R.string.sounds_and_notifications)).assertDoesNotExist()
    }

    /** Diagnostic frame sets are opt-in; only the three registered goldens participate in CI verification. */
    private fun captureSource(
        name: String,
        profile: Boolean,
    ) {
        val node = if (profile) rule.onNode(isDialog()) else rule.onRoot()
        val bitmap = node.captureToImage().asAndroidBitmap()
        transitionSources[name] = bitmap.copy(Bitmap.Config.ARGB_8888, false)
        if (!captureFrames) return
        val frames = File("build/detail-route-motion/$name").apply { mkdirs() }
        captureScreenRoboImage(File(frames, "source.png").path)
    }

    /**
     * Steps through 21 frames of the running route transition, checking that the first frame exposes the themed
     * backplate at the edge the moving page or growing card vacates, and saves goldens for frames 0, 6 and 20
     * (or every frame).
     */
    private fun exportTransitionFrame(
        frames: File?,
        name: String,
        frame: Int,
        bitmap: Bitmap,
    ) {
        if (frames != null) captureScreenRoboImage(File(frames, "frame-%03d.png".format(frame)).path)
        if (frame == 0) {
            // Keep the current failing image, rather than diagnosing stale tracked goldens.
            val diagnostic = File("build/detail-route-motion/diagnostics").apply { mkdirs() }
            File(diagnostic, "${name}_first.png").outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
        }
    }

    // Keep exact frame sampling and first, intermediate, settled and native-header assertions together.
    @Suppress("CyclomaticComplexMethod")
    private fun captureTransition(
        name: String,
        profile: Boolean,
    ) {
        val frames = if (captureFrames) File("build/detail-route-motion/$name").apply { mkdirs() } else null
        var intermediate: Bitmap? = null
        var settled: Bitmap? = null
        var handoff: Bitmap? = null
        val composerEntry = name.startsWith("composer_") && name.endsWith("_entry")
        // Only AMOLED cards draw outlines, so only there do details cards visibly fold into the composer.
        val borderlessPage = "_light" in name || "_dark" in name
        val settingsEntry = name.endsWith("_entry") || name.endsWith("_entry_back")
        val canMorph = profile || name.startsWith("composer_") || settingsEntry
        val morphs = !borderlessPage && canMorph
        val capturesSettledBody = morphs || profile || borderlessPage
        // Ordinary checks retain their timing; private exports include settled frames after preparation.
        for (frame in 0..(if (captureFrames) 31 else 22)) {
            val snapshotFrame = frame in listOf(0, 6, 20)
            val handoffFrame = composerEntry && frame == 16
            if (captureFrames || snapshotFrame || handoffFrame) {
                val node = if (profile) rule.onNode(isDialog()) else rule.onRoot()
                val bitmap = node.captureToImage().asAndroidBitmap()
                if ((morphs || borderlessPage) && frame == 6) {
                    intermediate = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                }
                if (capturesSettledBody && frame == 20) {
                    settled = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                }
                if (handoffFrame) {
                    handoff = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                }
                exportTransitionFrame(frames, name, frame, bitmap)
                if (frame == 0 && !borderlessPage) {
                    assertFirstFrameBackplate(name, bitmap)
                }
                if (!captureFrames && snapshotFrame && recordsGolden(name, frame)) {
                    visualErrors.checkSucceeds {
                        bitmap.captureRoboImage("src/test/snapshots/detail_motion_${name}_$frame.png")
                    }
                }
            }
            rule.mainClock.advanceTimeBy(16)
        }
        if (borderlessPage) {
            // Borderless themes move the route (a container from its control, or a slide back) instead of cutting.
            assertFalse(
                "$name must move instead of cutting",
                checkNotNull(intermediate).sameAs(checkNotNull(settled)),
            )
        }
        if (profile || borderlessPage) {
            // Borderless themes hand off their body once; no synthetic contour or dissolve is required.
            assertFalse(
                "$name must replace its source body at the destination",
                checkNotNull(settled).sameAs(transitionSources.getValue(name)),
            )
        }
        if (morphs) {
            assertIntermediateMotion(name, checkNotNull(intermediate), checkNotNull(settled))
        }
        handoff?.let {
            assertNativeComposerHeader(name, checkNotNull(intermediate), it, checkNotNull(settled))
        }
    }

    /**
     * RTL runs keep their pixel assertions but record one golden, the profile source frame. A reverse entry starts on
     * the settled entry frame and ends on the details source, and composer and members entries start on the
     * conversation details frame, so those frames repeat other goldens byte for byte.
     */
    private fun recordsGolden(
        name: String,
        frame: Int,
    ): Boolean =
        when {
            "_rtl" in name -> name == "profile_large_rtl" && frame == 0
            name.endsWith("_entry_back") -> frame == 6
            name.endsWith("_entry") && !name.startsWith("conversation_") -> frame != 0
            else -> true
        }

    private fun assertIntermediateMotion(
        name: String,
        middle: Bitmap,
        settled: Bitmap,
    ) {
        assertFalse("$name must move beyond its source pixels", middle.sameAs(transitionSources.getValue(name)))
        assertFalse("$name must contain intermediate motion before settling", middle.sameAs(settled))
    }

    private fun assertNativeComposerHeader(
        name: String,
        middle: Bitmap,
        handoff: Bitmap,
        settled: Bitmap,
    ) {
        val title =
            rule
                .onNodeWithText(app.getString(R.string.composer_settings), useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
        val left = title.left.toInt().coerceAtLeast(0)
        val top = title.top.toInt().coerceAtLeast(0)
        val width = title.width.toInt().coerceAtMost(settled.width - left)
        val height = title.height.toInt().coerceAtMost(settled.height - top)

        fun titlePixels(frame: Bitmap) = Bitmap.createBitmap(frame, left, top, width, height)

        val nativeTitle = titlePixels(settled)
        val middleDifference = titlePixelDifference(titlePixels(middle), nativeTitle)
        assertTrue(
            "$name must give the outline time to move before showing the full title",
            middleDifference > 0,
        )
        assertTrue(
            "$name must hand off to native header ink at its settled position",
            titlePixelDifference(titlePixels(handoff), nativeTitle) < middleDifference / 10,
        )
    }

    /** Allow for the final few percent of alpha while requiring glyphs in their final positions. */
    private fun titlePixelDifference(
        frame: Bitmap,
        settled: Bitmap,
    ): Long =
        (0 until settled.height).sumOf { y ->
            (0 until settled.width).sumOf { x ->
                val actual = frame.getPixel(x, y)
                val expected = settled.getPixel(x, y)
                abs(Color.red(actual) - Color.red(expected)).toLong()
            }
        }

    /**
     * Checks that the first frame shows the themed backplate: the chat's routes start as card bubbles over the morph
     * backplate, like nested Settings, and the other routes expose it at the edge the moving page vacates.
     */
    private fun assertFirstFrameBackplate(
        name: String,
        bitmap: Bitmap,
    ) {
        val morph = name.endsWith("_entry") || name.endsWith("_entry_back")
        val exposedLeft = name.endsWith("_back") == name.contains("_rtl")
        val edge = if (morph || exposedLeft) 1 else bitmap.width - 2
        val source = transitionSources[name].takeIf { name.endsWith("_back") }
        if (name.endsWith("_back")) checkNotNull(source) { "Back requires its actual settled source frame" }
        val message =
            if (morph) {
                "$name must draw the card morph over its backplate"
            } else {
                "$name must expose its themed backplate, not the window behind the moving page"
            }
        for (y in listOf(bitmap.height / 4, bitmap.height / 2, bitmap.height * 3 / 4)) {
            // A reverse starts with the outgoing page still covering this edge. Its
            // real source pixels, rather than a theme-color guess, define continuity.
            // Returning to the conversation keeps its native margin visible outside the morphing cards.
            val expected =
                if (name.endsWith("_entry_back")) {
                    checkNotNull(routeBackground)
                } else {
                    source?.getPixel(edge, y) ?: checkNotNull(morphBackplate)
                }
            assertEquals(message, expected, bitmap.getPixel(edge, y))
        }
    }

    /** Typed projected attachment; transport failures remain truthful without native storage/network. */
    private fun sharedAttachment(
        fileName: String,
        mediaType: String,
    ) = StateRecords.attachmentReference(
        fileName = fileName,
        mediaType = mediaType,
        locators = listOf(MediaLocatorFfi("blossom-v1", "https://media.example.com/$fileName")),
        ciphertextSha256 = "aa".repeat(32),
        plaintextSha256 = "bb".repeat(32),
        nonceHex = "cc".repeat(12),
    )

    private fun sharedAttachments() =
        listOf(
            sharedAttachment("trail.jpg", "image/jpeg"),
            sharedAttachment("trail-notes.pdf", "application/pdf"),
            sharedAttachment("trail-voice.ogg", "audio/ogg"),
        )

    /** Supplies typed native history for populated routes; transport stays unavailable without network. */
    private fun unavailableAttachmentRuntime(populated: Boolean): AppMarmotRuntime {
        val native =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name.substringBefore('-')) {
                    "equals" -> proxy === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(proxy)
                    "peerPqKeyAlerts" -> emptyList<dev.ipf.marmotkit.PeerPqKeyAlertFfi>()
                    "toString" -> "UnavailableAttachmentRuntime"
                    "npub" -> null
                    "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                    else -> error("Read unavailable in shared-content motion fixture: ${method.name}")
                }
            } as MarmotInterface
        val runtime =
            if (populated) {
                val categories =
                    listOf(
                        AttachmentCategoryFfi.IMAGE,
                        AttachmentCategoryFfi.FILE,
                        AttachmentCategoryFfi.AUDIO,
                    )
                val entries =
                    categories.zip(sharedAttachments()).mapIndexed { index, (category, reference) ->
                        AttachmentEntryFfi(
                            "44".repeat(32),
                            "44".repeat(32),
                            PEER_HEX,
                            1uL,
                            1uL,
                            1uL,
                            category,
                            AttachmentRoleFfi.SHARED,
                            MediaAttachmentOutcomeFfi.Accepted(index.toUInt(), reference),
                        )
                    }
                val history = GroupAttachmentFixture(entries)
                object : MarmotInterface by native {
                    override suspend fun attachmentLocalAssets(
                        accountRef: String,
                        groupIdHex: String,
                        targets: List<AttachmentLocalTargetFfi>,
                    ): List<AttachmentLocalAssetFfi> {
                        check(accountRef == ACCOUNT_REF && groupIdHex == GROUP_HEX)
                        // Projected fixtures have no retained plaintext; preserve one result per target.
                        return targets.map { localAssetFixture(null, 0u) }
                    }

                    override suspend fun attachmentHistoryPage(
                        account: String,
                        groupIdHex: String,
                        limit: UInt,
                        cursor: AttachmentHistoryCursor?,
                    ): AttachmentPageReadFfi {
                        check(account == ACCOUNT_REF && groupIdHex == GROUP_HEX)
                        return history.page(cursor)
                    }

                    override suspend fun attachmentHistoryVersion(
                        account: String,
                        groupIdHex: String,
                    ): AttachmentHistoryVersion {
                        check(account == ACCOUNT_REF && groupIdHex == GROUP_HEX)
                        return history.version()
                    }
                }
            } else {
                native
            }
        return AppMarmotRuntime("shared-motion-test", runtime)
    }
}
