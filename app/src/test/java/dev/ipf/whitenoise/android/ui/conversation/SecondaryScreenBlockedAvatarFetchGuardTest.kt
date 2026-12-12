package dev.ipf.whitenoise.android.ui.conversation

import android.graphics.Color
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.state.MessageStatus
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.automaticMediaBlockedFor
import dev.ipf.whitenoise.android.state.contactPicturePng
import dev.ipf.whitenoise.android.state.stateBAccount
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.ACCOUNT_ID
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SECOND_MEMBER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_HEX
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.SENDER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.TINY_PNG
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.group
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.membersSnapshot
import dev.ipf.whitenoise.android.ui.conversation.ZeroFetchGuardFixtures.timelineMessage
import dev.ipf.whitenoise.android.ui.conversation.messages.MessageDetailsScreen
import dev.ipf.whitenoise.android.ui.conversation.messages.messageDetailsRecipients
import dev.ipf.whitenoise.android.ui.conversation.messages.messageDetailsSenderAvatarUrl
import dev.ipf.whitenoise.android.ui.settings.BlockedUsersScreen
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Verifies secondary screens ([BlockedUsersScreen] and [MessageDetailsScreen]) never initiate remote avatar
 * fetches for blocked identities, pending/unresolved invites, or embedded published fallbacks inside private
 * contact handles, while eligible unblocked identities continue loading normally.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class SecondaryScreenBlockedAvatarFetchGuardTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val fetchedAvatarUrls = CopyOnWriteArrayList<String>()
    private val trackedControllers = mutableListOf<ConversationController>()
    private var activeFixture: MediaDownloadIntegrationFixture? = null

    /** Clears avatar caches and attaches a recording profile-image fetcher before each test. */
    @Before
    fun setUp() {
        AvatarImageLoader.clear()
        fetchedAvatarUrls.clear()
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            fetchedAvatarUrls += url
            TINY_PNG
        }
    }

    /** Releases controllers, fixtures, temporary stores, and avatar caches after each test. */
    @After
    fun tearDown() {
        trackedControllers.forEach { runCatching { it.onCleared() } }
        trackedControllers.clear()
        activeFixture?.state?.contactPictureStore?.save(
            ACCOUNT,
            SENDER_HEX,
            "",
            "",
            ContactPictureChange.Clear,
        ) { true }
        activeFixture?.close()
        activeFixture = null
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        fetchedAvatarUrls.clear()
    }

    /** [BlockedUsersScreen] triggers zero remote fetches for blocked users' published or fallback URLs. */
    @Test
    fun blockedUsersScreenPerformsZeroRemoteAvatarFetches() {
        val state = fixtureWithTwoProfiles().state
        state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(SENDER_HEX, isPrivate = false, createdAtMs = 1L))),
        )
        composeRule.setContent { WhiteNoiseTheme { BlockedUsersScreen(appState = state, onBack = {}) } }
        settleComposeEffects()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())
    }

    /**
     * [MessageDetailsScreen] suppresses remote fetches for blocked senders and private-contact handles whose
     * local file is missing while still fetching eligible unblocked senders normally.
     */
    @Test
    fun messageDetailsScreenBlocksBlockedSenderAndPrivateFallbackButFetchesUnblocked() {
        val state = fixtureWithTwoProfiles().state
        installMissingPrivateContactPicture(state, SENDER_HEX)
        state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(SENDER_HEX, isPrivate = false, createdAtMs = 1L))),
        )
        val controller =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = group(pending = false, name = "Team"),
                    initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                ),
            )
        val rawBlockedSource = checkNotNull(state.contactAvatarSource(SENDER_HEX, ACCOUNT))
        assertTrue(PrivateContactAvatarLoader.isPrivate(rawBlockedSource))
        val blockedRecord = timelineMessage(SENDER_HEX).record
        val eligibleRecord = timelineMessage(SECOND_MEMBER_HEX).record
        val showBlocked = mutableStateOf(true)
        composeRule.setContent {
            WhiteNoiseTheme {
                if (showBlocked.value) {
                    IncomingDetailsProbe(
                        record = blockedRecord,
                        senderName = "Mallory",
                        avatarUrl = messageDetailsSenderAvatarUrl(controller, state, SENDER_HEX),
                        allowRemoteFetch = !controller.automaticMediaBlockedFor(SENDER_HEX),
                    )
                } else {
                    IncomingDetailsProbe(
                        record = eligibleRecord,
                        senderName = "Bob",
                        avatarUrl = messageDetailsSenderAvatarUrl(controller, state, SECOND_MEMBER_HEX),
                        allowRemoteFetch = !controller.automaticMediaBlockedFor(SECOND_MEMBER_HEX),
                    )
                }
            }
        }
        settleComposeEffects()
        assertEquals(emptyList<String>(), fetchedAvatarUrls.toList())

        composeRule.runOnIdle { showBlocked.value = false }
        awaitAvatarUrl(ELIGIBLE_PICTURE_URL)
        assertEquals(listOf(ELIGIBLE_PICTURE_URL), fetchedAvatarUrls.toList())
    }

    @Composable
    @Suppress("FunctionNaming")
    private fun IncomingDetailsProbe(
        record: dev.ipf.marmotkit.AppMessageRecordFfi,
        senderName: String,
        avatarUrl: String?,
        allowRemoteFetch: Boolean,
    ) {
        MessageDetailsScreen(
            record = record,
            status = MessageStatus.Received,
            mine = false,
            senderDisplayName = senderName,
            senderNpub = "npub1probe",
            senderAvatarUrl = avatarUrl,
            allowSenderRemoteAvatarFetch = allowRemoteFetch,
            reactions = emptyList(),
            recipients = emptyList(),
            attachmentLabels = emptyList(),
            onDismissRequest = {},
            onCopy = {},
            mentionDisplayName = null,
        )
    }

    /**
     * Outgoing [MessageDetailsScreen] delivery lists skip remote avatar fetches for blocked recipients while
     * fetching eligible unblocked recipients normally.
     */
    @Test
    fun messageDetailsRecipientsSkipBlockedAndFetchEligibleMember() {
        val state = fixtureWithTwoProfiles().state
        state.runtimeMirrors.blocks.install(
            BlockListSnapshotFfi(1uL, listOf(BlockedUserFfi(SENDER_HEX, isPrivate = false, createdAtMs = 1L))),
        )
        val controller =
            track(
                ConversationController(
                    appState = state,
                    initialGroup = group(pending = false, name = "Team"),
                    initialMemberSnapshot = membersSnapshot(SENDER_HEX, SECOND_MEMBER_HEX),
                ),
            )
        val outgoingRecord = timelineMessage(ACCOUNT_ID).record.copy(direction = "sent")
        composeRule.setContent {
            WhiteNoiseTheme {
                MessageDetailsScreen(
                    record = outgoingRecord,
                    status = MessageStatus.Sent,
                    mine = true,
                    senderDisplayName = "Me",
                    senderNpub = "npub1me",
                    senderAvatarUrl = null,
                    reactions = emptyList(),
                    recipients = messageDetailsRecipients(controller, state, mine = true),
                    attachmentLabels = emptyList(),
                    onDismissRequest = {},
                    onCopy = {},
                    mentionDisplayName = null,
                )
            }
        }
        awaitAvatarUrl(ELIGIBLE_PICTURE_URL)
        settleComposeEffects()
        assertEquals(listOf(ELIGIBLE_PICTURE_URL), fetchedAvatarUrls.toList())
    }

    private fun fixtureWithTwoProfiles(): MediaDownloadIntegrationFixture {
        activeFixture?.close()
        val fixture =
            MediaDownloadIntegrationFixture(
                accounts = listOf(stateBAccount(ACCOUNT, ACCOUNT_ID).copy(running = true)),
                accountIdHexResolver = { candidate ->
                    when (candidate) {
                        ACCOUNT, ACCOUNT_ID -> ACCOUNT_ID
                        SENDER_HEX, SECOND_MEMBER_HEX -> candidate
                        else -> null
                    }
                },
                profileReader = { accountIdHex ->
                    when {
                        accountIdHex.equals(SENDER_HEX, ignoreCase = true) ->
                            profileMetadata("mallory", "Mallory", SENDER_PICTURE_URL)
                        accountIdHex.equals(SECOND_MEMBER_HEX, ignoreCase = true) ->
                            profileMetadata("bob", "Bob", ELIGIBLE_PICTURE_URL)
                        else -> null
                    }
                },
                profileDisplayNameReader = { accountIdHex ->
                    when {
                        accountIdHex.equals(SENDER_HEX, ignoreCase = true) -> "Mallory"
                        accountIdHex.equals(SECOND_MEMBER_HEX, ignoreCase = true) -> "Bob"
                        else -> null
                    }
                },
                profileRefreshRequest = {},
            )
        activeFixture = fixture
        runBlocking { fixture.state.warmProfilePresentationsBlocking(listOf(SENDER_HEX, SECOND_MEMBER_HEX)) }
        AvatarImageLoader.clear()
        fetchedAvatarUrls.clear()
        return fixture
    }

    private fun profileMetadata(
        name: String,
        displayName: String,
        picture: String,
    ) = UserProfileMetadataFfi(
        name = name,
        displayName = displayName,
        about = null,
        picture = picture,
        nip05 = null,
        lud16 = null,
    )

    private fun installMissingPrivateContactPicture(
        state: WhiteNoiseAppState,
        contactHex: String,
    ) {
        val store = state.contactPictureStore
        assertTrue(
            store.save(ACCOUNT, contactHex, "", "", ContactPictureChange.Replace(contactPicturePng(Color.BLUE))) {
                true
            },
        )
        val reference = checkNotNull(store.reference(ACCOUNT, contactHex))
        val root = state.appContext.noBackupFilesDir.resolve("contact-pictures")
        assertNotNull(reference)
        assertTrue(root.resolve(reference.owner).resolve(reference.fileName).delete())
        AvatarImageLoader.clearStoredAvatars()
    }

    private fun track(controller: ConversationController): ConversationController {
        trackedControllers += controller
        return controller
    }

    private fun settleComposeEffects() {
        repeat(5) {
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(30L)
        }
        composeRule.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitAvatarUrl(url: String) {
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idle()
            url in fetchedAvatarUrls
        }
    }

    private companion object {
        const val ELIGIBLE_PICTURE_URL = "https://cdn.example.invalid/bob-avatar.png"
    }
}
