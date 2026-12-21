package dev.ipf.whitenoise.android.state

import android.app.Application
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatConversationKindFfi
import dev.ipf.marmotkit.MarkdownInlineFfi
import dev.ipf.marmotkit.PresentedChatRowFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.AccountSwitchPreloadPolicy.INTERACTIVE_LOCAL_ROWS
import dev.ipf.whitenoise.android.ui.mdMention
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.atomic.AtomicReference

/** Account id of the profile that test chat previews mention. */
internal val PREVIEW_MENTION_ID = "0c".repeat(32)

/** The bech32 reference test chat previews use to mention [PREVIEW_MENTION_ID]. */
internal val PREVIEW_MENTION_NPUB = "npub1" + "m".repeat(58)

/** Returns [row] with a last message that mentions [PREVIEW_MENTION_NPUB]. */
internal fun withPreviewMention(row: PresentedChatRowFfi): PresentedChatRowFfi =
    row.copy(
        row =
            row.row.copy(
                lastMessage =
                    stateBChatPreview().copy(
                        messageIdHex = "mention-${row.row.groupIdHex}",
                        plaintext = "hi nostr:$PREVIEW_MENTION_NPUB",
                        contentTokens = mdParagraphDoc(MarkdownInlineFfi.Text("hi "), mdMention(PREVIEW_MENTION_NPUB)),
                    ),
            ),
    )

/**
 * Invariant gate for #5792: an account switch publishes with the target's chat-preview mention names already
 * cached, so the first chat-list frame never shows a raw npub for a mention whose name is stored.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class AccountSwitchPreviewMentionCoverageTest {
    private val context: Application = RuntimeEnvironment.getApplication()

    /** Resets shared image caches and the test codec transport before each test. */
    @Before
    fun setUp() {
        AvatarImageLoader.clear()
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
    }

    /** Restores shared image caches and the test codec transport after each test. */
    @After
    fun tearDown() {
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        AvatarImageLoader.clear()
    }

    /** A target chat preview's stored mention name is cached when a cold or idle-warmed switch publishes. */
    @Test
    fun previewMentionNamesResolveWhenColdAndWarmSwitchesPublish() =
        runBlocking {
            val fixture =
                NotificationBootstrapTestFixture(
                    context = context,
                    accounts = listOf(account(ACCOUNT_A, "0a".repeat(32)), account(ACCOUNT_B, "0b".repeat(32))),
                    emitStartupNotification = false,
                    onPresentedRows = { label ->
                        listOf(if (label == ACCOUNT_B) withPreviewMention(presentedRow(label)) else presentedRow(label))
                    },
                    accountIdHexResolver = { ref -> PREVIEW_MENTION_ID.takeIf { ref == PREVIEW_MENTION_NPUB } },
                    onUserProfile = { id -> mentionProfile().takeIf { id == PREVIEW_MENTION_ID } },
                )
            try {
                fixture.use {
                    fixture.bootstrap()
                    val app = fixture.appState
                    app.setAppInForeground(true)
                    val nameAtPublish = AtomicReference<String?>()

                    suspend fun switchTo(label: String) {
                        nameAtPublish.set(null)
                        val switched =
                            fixture.runOnMainLooperPumping {
                                withTimeout(SWITCH_TIMEOUT_MS) {
                                    app.setActiveAccount(
                                        label,
                                        preloadPolicy = INTERACTIVE_LOCAL_ROWS,
                                        onActivated = {
                                            if (label == ACCOUNT_B) {
                                                val name = app.mentionDisplayNameFor(label, PREVIEW_MENTION_NPUB)
                                                nameAtPublish.set(name)
                                            }
                                        },
                                    )
                                }
                            }
                        assertTrue(switched)
                    }

                    app.shortcutSwitchWarmCache.clear()
                    switchTo(ACCOUNT_B)
                    assertEquals("cold switch must publish the stored mention name", MENTION_NAME, nameAtPublish.get())

                    switchTo(ACCOUNT_A)
                    assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                    switchTo(ACCOUNT_B)
                    assertEquals("idle-warmed switch must publish the mention name", MENTION_NAME, nameAtPublish.get())
                }
            } finally {
                fixture.appState.notificationScope.cancel()
                fixture.appState.mutationsScope.cancel()
            }
        }

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        const val MENTION_NAME = "Mallory"
        const val SWITCH_TIMEOUT_MS = 5_000L

        /** Creates one signed-in local-signing account summary. */
        fun account(
            label: String,
            id: String,
        ) = AccountSummaryFfi(label, id, true, false, false, true, false)

        /** Creates one minimal group chat row for [accountRef]. */
        fun presentedRow(accountRef: String): PresentedChatRowFfi =
            ChatListReconnectFixtures.presentedRow(
                notificationChatListRow().copy(
                    groupIdHex = (if (accountRef == ACCOUNT_A) "da" else "db").repeat(32),
                    title = "Chat $accountRef",
                    groupName = "Chat $accountRef",
                    conversationKind = ChatConversationKindFfi.GROUP,
                    lastMessage = null,
                ),
            )

        /** Public profile metadata for the mentioned account. */
        fun mentionProfile() =
            UserProfileMetadataFfi(
                name = MENTION_NAME,
                displayName = MENTION_NAME,
                about = null,
                picture = null,
                banner = null,
                nip05 = null,
                lud16 = null,
            )
    }
}
