package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.snapshots.Snapshot
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.MdkReferenceDecoder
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
import org.junit.Assert.assertTrue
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

    /** An upgrade moves a chat's hidden messages in the background while the upgraded chat is drawn. */
    @Test
    fun conversationReadsItsHiddenMessagesWhenAnUpgradeMovesThem() {
        val app = appState()
        val upgraded = "bb22"
        runBlocking { assertTrue(app.hideMessageForMe(ACCOUNT, group, "1111111111111111")) }
        readDuringComposition(first = { app.moveHiddenMessagesForGroup(ACCOUNT, group, upgraded) }) {
            assertEquals(setOf("1111111111111111"), app.cachedHiddenMessageIdsInGroup(ACCOUNT, upgraded))
        }
    }

    /** Removing a group from this device clears its draft in the background while the chat list shows it. */
    @Test
    fun chatListReadsADraftThatBackgroundRemovalClears() {
        val drafts = DraftStore(InMemoryDraftPersistence())
        readDuringComposition(first = { drafts.replaceFromAuthoritative(ACCOUNT, group, null, null) }) {
            assertNull(drafts.get(ACCOUNT, group))
        }
    }

    /** Read-aloud looks up a mentioned profile in the background while a bubble shows the same mention. */
    @Test
    fun bubbleReadsAProfileRevisionThatReadAloudCreates() {
        val revisions = ProfileAccountRevisions(maxEntries = 8)
        readDuringComposition(first = { revisions.revision(group) }) {
            assertEquals(0, revisions.revision(group).account)
        }
    }

    /** Background work loads the reference decoder first; a separate class loader repeats that first load. */
    @Test
    fun screenReadsTheReferenceDecoderWhenBackgroundWorkLoadsIt() {
        readFreshObject(MdkReferenceDecoder::class.java, "observeProseRevision")
    }

    /** Attaching the runtime loads the avatar loader first, while a chat list may be drawing avatars. */
    @Test
    fun screenReadsTheAvatarLoaderWhenTheRuntimeAttachLoadsIt() {
        readFreshObject(AvatarImageLoader::class.java, "currentCacheLifetime")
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

    /** Loads a new copy of the Kotlin object [type] on a background thread, then calls its [reader]. */
    private fun readFreshObject(
        type: Class<*>,
        reader: String,
    ) {
        val loader =
            object : ClassLoader(type.classLoader) {
                override fun loadClass(
                    name: String,
                    resolve: Boolean,
                ): Class<*> {
                    if (name != type.name && !name.startsWith("${type.name}$")) return super.loadClass(name, resolve)
                    return findLoadedClass(name) ?: run {
                        val path = name.replace('.', '/') + ".class"
                        val bytes = checkNotNull(type.classLoader).getResourceAsStream(path).use { it.readBytes() }
                        defineClass(name, bytes, 0, bytes.size)
                    }
                }
            }
        lateinit var fresh: Class<*>
        readDuringComposition(first = { fresh = Class.forName(type.name, true, loader) }) {
            // Kotlin appends the module name to an internal function's name.
            val method = fresh.methods.first { it.name.substringBefore('$') == reader }
            method.invoke(fresh.getField("INSTANCE").get(null))
        }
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
