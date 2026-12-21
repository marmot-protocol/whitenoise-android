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
import dev.ipf.whitenoise.android.ui.mdDoc
import dev.ipf.whitenoise.android.ui.mdMention
import dev.ipf.whitenoise.android.ui.mdParagraph
import dev.ipf.whitenoise.android.ui.mdParagraphDoc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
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
            withMentionFixture({ MENTION_NAME }) { fixture ->
                val app = fixture.appState
                app.shortcutSwitchWarmCache.clear()
                val cold = switchTo(fixture, ACCOUNT_B)
                assertEquals("cold switch must publish the stored mention name", MENTION_NAME, cold)

                switchTo(fixture, ACCOUNT_A)
                assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                val warm = switchTo(fixture, ACCOUNT_B)
                assertEquals("idle-warmed switch must publish the mention name", MENTION_NAME, warm)
            }
        }

    /** A name stored after a warm snapshot was taken replaces the snapshot's older name once the switch publishes. */
    @Test
    fun mentionRenamedWhileAwayShowsTheStoredNameAfterSwitchBack() =
        runBlocking {
            val storedName = AtomicReference(MENTION_NAME)
            withMentionFixture({ storedName.get() }) { fixture ->
                val app = fixture.appState
                switchTo(fixture, ACCOUNT_B)
                switchTo(fixture, ACCOUNT_A)
                assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                storedName.set(RENAMED)

                val firstFrame = switchTo(fixture, ACCOUNT_B)
                assertEquals("the warm snapshot keeps the first frame named", MENTION_NAME, firstFrame)
                fixture.runOnMainLooperPumping {
                    awaitMainLooper { app.mentionDisplayNameFor(ACCOUNT_B, PREVIEW_MENTION_NPUB) == RENAMED }
                }
            }
        }

    /** Mentions past the row's preview budget do not use up the preload cap before a later row's visible mention. */
    @Test
    fun previewMentionCapCountsOnlyMentionsTheRowPaints() {
        val hidden = (0 until 32).map { "npub1" + it.toString().padStart(58, 'h') }.map(::mdMention)
        val sameParagraph = mdParagraphDoc(MarkdownInlineFfi.Text("x".repeat(200)), *hidden.toTypedArray())
        val nextParagraph = mdDoc(mdParagraph("x".repeat(199)), mdParagraph(hidden))
        for (long in listOf(sameParagraph, nextParagraph)) {
            val rows =
                listOf(
                    withPreviewMention(presentedRow(ACCOUNT_A)).row.let {
                        it.copy(lastMessage = it.lastMessage?.copy(contentTokens = long))
                    },
                    withPreviewMention(presentedRow(ACCOUNT_B)).row,
                )

            assertEquals(listOf(PREVIEW_MENTION_NPUB), previewMentionReferences(rows))
        }
    }

    /** A member who cleared their name while the viewer was away stops showing the snapshot's old name. */
    @Test
    fun mentionClearedWhileAwayDropsTheOldName() =
        runBlocking {
            val storedName = AtomicReference<String?>(MENTION_NAME)
            withMentionFixture({ storedName.get() }) { fixture ->
                val app = fixture.appState
                switchTo(fixture, ACCOUNT_B)
                switchTo(fixture, ACCOUNT_A)
                assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                storedName.set(null)

                assertEquals(MENTION_NAME, switchTo(fixture, ACCOUNT_B))
                fixture.runOnMainLooperPumping {
                    awaitMainLooper { app.mentionDisplayNameFor(ACCOUNT_B, PREVIEW_MENTION_NPUB) != MENTION_NAME }
                }
            }
        }

    /** A newer name that lands while the recheck reads stays; the recheck's older read is dropped. */
    @Test
    fun nameThatLandsDuringTheRecheckIsKept() =
        runBlocking {
            val storedName = AtomicReference<String?>(MENTION_NAME)
            val race = AtomicBoolean(false)
            val recheckRead = CountDownLatch(1)
            lateinit var app: WhiteNoiseAppState
            val profileRead = {
                val stored = storedName.get()
                if (race.compareAndSet(true, false)) {
                    val newer = AccountSwitchProfileSeed(PREVIEW_MENTION_ID, mentionProfile(NEWEST), NEWEST, null)
                    runBlocking {
                        withTimeout(SWITCH_TIMEOUT_MS) {
                            withContext(Dispatchers.Main) { app.applyAccountSwitchProfileSeed(newer) }
                        }
                    }
                    recheckRead.countDown()
                }
                stored
            }
            withMentionFixture(profileRead) { fixture ->
                app = fixture.appState
                switchTo(fixture, ACCOUNT_B)
                switchTo(fixture, ACCOUNT_A)
                assertTrue(app.warmShortcutAccountSnapshot(ACCOUNT_B))
                storedName.set(RENAMED)
                race.set(true)

                switchTo(fixture, ACCOUNT_B)
                val olderReadApplied =
                    fixture.runOnMainLooperPumping {
                        awaitMainLooper { recheckRead.count == 0L }
                        runCatching {
                            awaitMainLooper(RECHECK_SETTLE_MS) {
                                app.mentionDisplayNameFor(ACCOUNT_B, PREVIEW_MENTION_NPUB) == RENAMED
                            }
                        }.isSuccess
                    }
                assertFalse("the recheck must not replace a newer name with its older read", olderReadApplied)
                assertEquals(NEWEST, app.mentionDisplayNameFor(ACCOUNT_B, PREVIEW_MENTION_NPUB))
            }
        }

    /** Runs [block] on a bootstrapped two-account fixture whose B preview mentions a profile named [storedName]. */
    private suspend fun withMentionFixture(
        storedName: () -> String?,
        block: suspend (NotificationBootstrapTestFixture) -> Unit,
    ) {
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                accounts = listOf(account(ACCOUNT_A, "0a".repeat(32)), account(ACCOUNT_B, "0b".repeat(32))),
                emitStartupNotification = false,
                onPresentedRows = { label ->
                    listOf(if (label == ACCOUNT_B) withPreviewMention(presentedRow(label)) else presentedRow(label))
                },
                accountIdHexResolver = { ref -> PREVIEW_MENTION_ID.takeIf { ref == PREVIEW_MENTION_NPUB } },
                onUserProfile = { id -> mentionProfile(storedName()).takeIf { id == PREVIEW_MENTION_ID } },
            )
        try {
            fixture.use {
                fixture.bootstrap()
                fixture.appState.setAppInForeground(true)
                block(fixture)
            }
        } finally {
            fixture.appState.notificationScope.cancel()
            fixture.appState.mutationsScope.cancel()
        }
    }

    /** Switches to [label] and returns the B preview mention name cached when the switch publishes. */
    private suspend fun switchTo(
        fixture: NotificationBootstrapTestFixture,
        label: String,
    ): String? {
        val app = fixture.appState
        val nameAtPublish = AtomicReference<String?>()
        val switched =
            fixture.runOnMainLooperPumping {
                withTimeout(SWITCH_TIMEOUT_MS) {
                    app.setActiveAccount(
                        label,
                        preloadPolicy = INTERACTIVE_LOCAL_ROWS,
                        onActivated = { nameAtPublish.set(app.mentionDisplayNameFor(label, PREVIEW_MENTION_NPUB)) },
                    )
                }
            }
        assertTrue(switched)
        return nameAtPublish.get()
    }

    private companion object {
        const val ACCOUNT_A = "account-a"
        const val ACCOUNT_B = "account-b"
        const val MENTION_NAME = "Mallory"
        const val RENAMED = "Mallory Vale"
        const val NEWEST = "Mallory V."
        const val RECHECK_SETTLE_MS = 500L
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
        fun mentionProfile(name: String?) =
            UserProfileMetadataFfi(
                name = name,
                displayName = name,
                about = null,
                picture = null,
                banner = null,
                nip05 = null,
                lud16 = null,
            )
    }
}
