package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.StateObject
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.core.MdkReferenceDecoder
import dev.ipf.whitenoise.android.core.createStateForRunningScreens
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap

private const val APP_PACKAGE = "dev.ipf.whitenoise."

/** Finds the lazy fields whose first use creates Compose state, by using each one it can reach. */
private class LazyComposeStateSearch {
    private val seen = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
    private val lazies = ArrayDeque<Pair<String, Lazy<*>>>()

    /** Names every such field reachable from [root], as `Owner.field`. */
    fun holders(root: Any): Set<String> {
        val found = mutableSetOf<String>()
        holdsState(root)
        while (lazies.isNotEmpty()) {
            val (name, lazy) = lazies.removeFirst()
            if (lazy.value?.let(::holdsState) == true) found += name
        }
        return found
    }

    /** Walks the app's own objects from [start], queues their lazy fields and returns whether one holds state. */
    private fun holdsState(start: Any): Boolean {
        val pending = ArrayDeque<Any>().apply { add(start) }
        var holds = false
        while (pending.isNotEmpty()) {
            val value = pending.removeFirst()
            if (seen.add(value)) {
                holds = holds || value is StateObject
                pending.addAll(heldBy(value))
            }
        }
        return holds
    }

    /** What [owner] holds now, as a collection or in its fields. */
    private fun heldBy(owner: Any): List<Any> = elements(owner) + heldByFields(owner)

    /** What [owner]'s fields hold now. A lazy field is queued instead of being used here. */
    private fun heldByFields(owner: Any): List<Any> =
        appFields(owner).mapNotNull { field ->
            val held = field.apply { isAccessible = true }.get(owner)
            if (held is Lazy<*>) {
                lazies += "${field.declaringClass.simpleName}.${field.name.removeSuffix("\$delegate")}" to held
                null
            } else {
                held
            }
        }

    /** The entries of a map, collection or array. Compose's own collections are state themselves, so they are not. */
    private fun elements(owner: Any): List<Any> =
        when (owner) {
            is StateObject -> emptyList()
            is Map<*, *> -> (owner.keys + owner.values).filterNotNull()
            is Collection<*> -> owner.filterNotNull()
            is Array<*> -> owner.filterNotNull()
            else -> emptyList()
        }

    /** The fields the app declares for [owner], which can be the application itself. */
    private fun appFields(owner: Any): List<Field> =
        generateSequence<Class<*>>(owner.javaClass) { it.superclass }
            .takeWhile { it.name.startsWith(APP_PACKAGE) }
            .flatMap { it.declaredFields.asSequence() }
            .filterNot { it.type.isPrimitive || Modifier.isStatic(it.modifiers) }
            .toList()
}

/** Lazy collections with and without Compose state, for checking [LazyComposeStateSearch] itself. */
@Suppress("unused") // Read by reflection.
private class LazyCollections {
    private val map by lazy { mapOf("key" to mutableStateOf(1)) }
    private val nested by lazy { listOf(arrayOf(mutableStateOf(1))) }
    private val plain by lazy { mapOf("key" to listOf(1)) }
}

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

    /** A screen that read the moved list must hear about the next hide, even one made right after the move. */
    @Test
    fun nextHideAfterAnUpgradeReachesTheScreen() {
        val app = appState()
        val upgraded = "bb22"
        val key = checkNotNull(MessageHidePreferences.preferenceKey(ACCOUNT, upgraded))
        val changed = mutableSetOf<Any>()
        val observer = Snapshot.registerApplyObserver { states, _ -> changed.addAll(states) }
        try {
            runBlocking {
                assertTrue(app.hideMessageForMe(ACCOUNT, group, "1111111111111111"))
                app.moveHiddenMessagesForGroup(ACCOUNT, group, upgraded)
                changed.clear()
                assertTrue(app.hideMessageForMe(ACCOUNT, upgraded, "2222222222222222"))
            }
            Snapshot.sendApplyNotifications()
        } finally {
            observer.dispose()
        }
        val list = checkNotNull(app.hiddenMessageIdsByAccountGroup[key])
        assertTrue(list in changed)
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

    /** Warming a message's mentions can be the first use. The field is read directly, so a lazy one fails here. */
    @Test
    fun referenceDecoderIsLoadedWithTheAppState() {
        val field = RuntimeMirrors::class.java.getDeclaredField("referenceDecoder").apply { isAccessible = true }

        assertSame(MdkReferenceDecoder, field.get(appState().runtimeMirrors))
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
                "ui/conversation/DetachedStagedAttachments.kt",
                "ui/settings/RelayHealthState.kt",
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

    /** The disappearing-message observer asks which accounts finished setup before the first screen shows it. */
    @Test
    fun firstScreenReadsAccountSetupThatTheRetentionObserverUsesFirst() {
        val app = appState()
        readDuringComposition(first = { app.accountSetup.needsRecovery(ACCOUNT) }) {
            assertNull(app.accountSetup.controller)
            assertFalse(app.accountSetup.needsRecovery(ACCOUNT))
        }
    }

    /** A notification with an emoji code in a name can be the first to use the emoji list, while a screen draws. */
    @Test
    fun screenReadsTheEmojiListThatANotificationUsesFirst() {
        val application = RuntimeEnvironment.getApplication() as WhiteNoiseApplication
        readDuringComposition(first = { application.customEmojiStore.load() }) {
            val emoji = application.customEmojiStore.emoji
            assertTrue(emoji.entries.isEmpty())
        }
    }

    /** A screen that read the new emoji store must hear about the list that the same background use then loads. */
    @Test
    fun theFirstLoadedEmojiListReachesTheScreen() {
        val application = RuntimeEnvironment.getApplication() as WhiteNoiseApplication
        val changed = mutableSetOf<Any>()
        val observer = Snapshot.registerApplyObserver { states, _ -> changed.addAll(states) }
        val read = mutableSetOf<Any>()
        try {
            val store = application.customEmojiStore
            Snapshot.observe(readObserver = { read += it }) { store.emoji }
            runBlocking { store.load() }
            Snapshot.sendApplyNotifications()
        } finally {
            observer.dispose()
        }
        assertEquals(1, read.size)
        assertTrue(read.single() in changed)
    }

    /**
     * A lazy field that creates Compose state has the same fault as a registry. The search runs each one, so state
     * further down is found too, and the app state leads to the application's own fields. The ones left are only
     * created on the main thread, which is where screens compose, or through [createStateForRunningScreens].
     * Create a new holder with the app state instead of adding it here.
     */
    @Test
    fun lazyHoldersOfComposeStateStayWithTheReviewedOwners() {
        val createdOnTheMainThread =
            setOf(
                "AppConversationDictation.owner",
                "WhiteNoiseAppState.appReviewDemo",
                "WhiteNoiseAppState.composerToolbarPreference",
                "WhiteNoiseAppState.friendsOnMarmot",
                "WhiteNoiseAppState.notificationPreviewSettings",
                "WhiteNoiseAppState.voiceNotesLazy",
                "WhiteNoiseApplication.appStateDelegate",
                "WhiteNoiseApplication.builtinEmojiSetChoices",
                "WhiteNoiseApplication.mainShellProcessStateDelegate",
                "WhiteNoiseApplication.recentEmojiRecentsOwner",
            )

        val createdForRunningScreens = setOf("WhiteNoiseApplication.customEmojiStoreDelegate")

        assertEquals(createdOnTheMainThread + createdForRunningScreens, LazyComposeStateSearch().holders(appState()))
    }

    /** State kept inside a lazy map or list is found too, so a holder can't hide behind a collection. */
    @Test
    fun lazyStateInsideACollectionIsFound() {
        val found = LazyComposeStateSearch().holders(LazyCollections())
        assertEquals(setOf("LazyCollections.map", "LazyCollections.nested"), found)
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
