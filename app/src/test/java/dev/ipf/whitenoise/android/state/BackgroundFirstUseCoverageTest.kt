package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.mainKotlinFiles
import dev.ipf.whitenoise.android.mainSourceFile
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.ACCOUNT
import dev.ipf.whitenoise.android.state.InviteAcceptanceTestData.appState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Background work can be the first user of app-wide Compose state while a screen is being composed. The composition
 * reads through a snapshot taken when it began, so state created after that made the read throw and closed the app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackgroundFirstUseCoverageTest {
    private val group = "aa11"

    /** The chat list's upgrade check looks up saved agent targets while the opened conversation reads its own. */
    @Test
    fun conversationReadsItsAgentTargetWhenTheUpgradeCheckUsesTargetsFirst() {
        val app = appState()
        readDuringComposition(first = { app.chatPreferenceIds(ACCOUNT, emptyList()) }) {
            assertNull(app.agentMessageTargetPreferences.targetPubkeyHex(ACCOUNT, group))
        }
    }

    /** A background read finds the hidden-message list unreadable while a screen checks whether to say so. */
    @Test
    fun screenReadsHiddenListRecoveryWhenABackgroundReadStartsIt() {
        val app = appState()
        val key = checkNotNull(MessageHidePreferences.preferenceKey(ACCOUNT, group))
        readDuringComposition(first = { app.scheduleHiddenMessageStoreRecovery(key) }) {
            assertFalse(app.hiddenMessageStoreNeedsAttention(ACCOUNT, group))
            assertEquals(0, app.hiddenMessageStoreRecoveryRevision)
        }
    }

    /** The native runtime attaches on a background thread while the chat list looks for pending invites. */
    @Test
    fun chatListReadsTheInviteSignalWhenTheRuntimeAttachesInTheBackground() {
        val app = appState()
        readDuringComposition(first = { app.publishExternalTreeInviteRuntime {} }) {
            app.externalTreeInviteRuntimeSignal().value
        }
    }

    /**
     * A registry that creates its holder on first use lets a background thread create it during a composition. Each one
     * left either holds no Compose state or is only looked up by screens and main-thread work. Put a new holder of
     * Compose state in [RuntimeMirrors] instead of adding it here.
     */
    @Test
    fun firstUseRegistriesStayWithTheReviewedOwners() {
        val withoutComposeState =
            setOf(
                "state/AttachmentCollectionRegistry.kt",
                "state/AttachmentHandoffState.kt",
                "ui/chats/newchat/LeftCreation.kt",
            )
        val lookedUpByScreensOnly =
            setOf(
                "ui/settings/AuditLogExportState.kt",
                "ui/settings/KeyPackageDeletionState.kt",
                "ui/settings/RelayListModel.kt",
                "ui/settings/RelayListSession.kt",
            )
        val root = mainSourceFile()
        val registries =
            mainKotlinFiles()
                .filter { "WeakHashMap<WhiteNoiseAppState," in it.readText() }
                .mapTo(mutableSetOf()) { it.relativeTo(root).invariantSeparatorsPath }

        assertEquals(withoutComposeState + lookedUpByScreensOnly, registries)
    }

    /** Takes a composition's snapshot, runs [first] on a background thread, then runs [read] in that snapshot. */
    private fun readDuringComposition(
        first: suspend () -> Unit,
        read: () -> Unit,
    ) {
        val composition = Snapshot.takeMutableSnapshot()
        try {
            runBlocking { withContext(Dispatchers.IO) { first() } }
            composition.enter(read)
        } finally {
            composition.dispose()
        }
    }
}
