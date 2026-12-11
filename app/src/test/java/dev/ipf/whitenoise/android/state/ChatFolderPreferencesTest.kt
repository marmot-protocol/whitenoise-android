package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatFolderPreferencesTest {
    private lateinit var store: ChatFolderPreferences

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context
            .getSharedPreferences("whitenoise.chat_folders", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context
            .getSharedPreferences(ChatFolderSecureStore.SECURE_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        store = ChatFolderPreferences(context)
    }

    /** Upgrade preserves all old definitions and seeds Chats once, including after deliberate deletion. */
    @Test fun chatsMigrationPreservesEditedRulesMembershipAndRelativeOrder() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val custom = store.createFolder("acct-a", "Edited")!!
        store.setFolderRule("acct-a", custom.id, ChatFolderRule(keyword = "work"))
        store.setChatInFolder("acct-a", custom.id, "g1", true)
        store.deleteFolder("acct-a", ChatFolderPreferences.SYSTEM_FOLDER_CHATS_ID)
        val oldOrder = store.foldersFor("acct-a").map { it.id }
        store.secureStore.writeAllLocked(mapOf("cf:acct-a:v" to "2"))
        val migrated = ChatFolderPreferences(context)
        val folders = migrated.foldersFor("acct-a")
        assertEquals(ChatFolderPreferences.SYSTEM_FOLDER_CHATS_ID, folders.first().id)
        assertEquals(oldOrder, folders.drop(1).map { it.id })
        assertEquals(ChatFolderRule(keyword = "work"), migrated.folderRule("acct-a", custom.id))
        assertEquals(setOf("g1"), migrated.membershipFor("acct-a", custom.id))
        assertEquals(
            ChatFolderRule(includeAll = true, includeMuted = true),
            migrated.folderRule("acct-a", folders.first().id),
        )
        migrated.deleteFolder("acct-a", folders.first().id)
        assertEquals(oldOrder, ChatFolderPreferences(context).foldersFor("acct-a").map { it.id })
    }

    /** Exclusions survive process recreation, stay account-local, and a deliberate manual add clears them. */
    @Test fun exclusionRoundTripsAndReAddIsReversibleWithoutChangingRules() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val folder = store.createFolder("acct-a", "Unread")!!
        val rule = ChatFolderRule(unreadOnly = true)
        store.setFolderRule("acct-a", folder.id, rule)
        store.setChatInFolder("acct-a", folder.id, "G1", true)
        assertTrue(store.excludeChat("acct-a", folder.id, " G1 "))
        assertEquals(emptySet<String>(), store.membershipFor("acct-a", folder.id))
        val reloaded = ChatFolderPreferences(context)
        assertEquals(setOf("g1"), reloaded.excludedChats("acct-a", folder.id))
        assertEquals(emptySet<String>(), reloaded.excludedChats("acct-b", folder.id))
        assertEquals(rule, reloaded.folderRule("acct-a", folder.id))
        assertTrue(reloaded.setChatInFolder("acct-a", folder.id, "g1", true))
        assertEquals(emptySet<String>(), ChatFolderPreferences(context).excludedChats("acct-a", folder.id))
        assertEquals(setOf("g1"), reloaded.membershipFor("acct-a", folder.id))
        reloaded.excludeChat("acct-a", folder.id, "g1")
        reloaded.deleteFolder("acct-a", folder.id)
        assertFalse(reloaded.excludeChat("acct-a", folder.id, "g1"))
        assertEquals(emptySet<String>(), ChatFolderPreferences(context).excludedChats("acct-a", folder.id))
    }

    /** Restore lifts the exclusion: a former manual member returns, a rule-matched chat is not made a member. */
    @Test fun restoreExcludedChatReturnsOnlyFormerManualMembers() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val plain = store.createFolder("acct-a", "Work")!!
        store.setChatInFolder("acct-a", plain.id, "g1", true)
        store.setChatInFolder("acct-a", plain.id, "g3", true)
        store.excludeChat("acct-a", plain.id, "g1")
        assertFalse(store.restoreExcludedChat("acct-a", plain.id, "g2"))
        store.excludeChat("acct-a", plain.id, "g3")
        assertEquals(emptySet<String>(), store.membershipFor("acct-a", plain.id))
        assertTrue(store.restoreExcludedChat("acct-a", plain.id, " G1 "))
        assertEquals(setOf("g3"), store.excludedChats("acct-a", plain.id))
        assertTrue(store.restoreExcludedChat("acct-a", plain.id, "g3"))
        val reloaded = ChatFolderPreferences(context)
        assertEquals(emptySet<String>(), reloaded.excludedChats("acct-a", plain.id))
        assertEquals(setOf("g1", "g3"), reloaded.membershipFor("acct-a", plain.id))

        val unread = store.createFolder("acct-a", "Unread")!!
        store.setFolderRule("acct-a", unread.id, ChatFolderRule(unreadOnly = true))
        store.setChatInFolder("acct-a", unread.id, "hand-added", true)
        store.excludeChat("acct-a", unread.id, "hand-added")
        store.excludeChat("acct-a", unread.id, "rule-matched")
        assertTrue(store.restoreExcludedChat("acct-a", unread.id, "hand-added"))
        assertTrue(store.restoreExcludedChat("acct-a", unread.id, "rule-matched"))
        assertEquals(setOf("hand-added"), store.membershipFor("acct-a", unread.id))
    }

    /** An editor draft saved after a restore keeps the restored member; before it, the hidden claim survives. */
    @Test fun draftSavesKeepAnExcludedMembersClaimAndRestoreSurvivesThem() {
        val folder = store.createFolder("acct-a", "Work")!!
        store.setChatInFolder("acct-a", folder.id, "g1", true)
        store.excludeChat("acct-a", folder.id, "g1")
        val draft = store.membershipFor("acct-a", folder.id)
        store.commitFolderDraft("acct-a", folder.id, "Renamed", "", draft, null)
        assertEquals(setOf("g1"), store.excludedChats("acct-a", folder.id))
        store.restoreExcludedChat("acct-a", folder.id, "g1")
        store.commitFolderDraft("acct-a", folder.id, "Again", "", store.membershipFor("acct-a", folder.id), null)
        assertEquals(setOf("g1"), store.membershipFor("acct-a", folder.id))
        assertEquals(emptySet<String>(), store.excludedChats("acct-a", folder.id))
    }

    /** Sort is persisted with the draft and unknown future values retain safe recent ordering. */
    @Test fun sortRoundTripsWithDraftAndIsAccountLocal() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val folder = store.createFolder("acct-a", "Work")!!
        store.commitFolderDraft("acct-a", folder.id, "Sorted", "", emptySet(), null, sort = ChatFolderSort.NAME)
        val reloaded = ChatFolderPreferences(context)
        assertEquals(ChatFolderSort.NAME, reloaded.foldersFor("acct-a").first { it.id == folder.id }.sort)
        assertTrue(reloaded.foldersFor("acct-b").all { it.sort == ChatFolderSort.RECENT })
        val stored = reloaded.secureStore.readAllLocked()
        val key = stored.keys.single { it.startsWith("cf:acct-a:") && it.endsWith("folders") }
        reloaded.secureStore.writeAllLocked(mapOf(key to stored.getValue(key).replace("NAME", "FUTURE")))
        val loadedFolder = ChatFolderPreferences(context).foldersFor("acct-a").first { it.id == folder.id }
        assertEquals(ChatFolderSort.RECENT, loadedFolder.sort)
    }

    @Test
    fun firstReadSeedsAllFourStandardFoldersInOrder() {
        val folders = store.foldersFor("acct-a")
        assertEquals(
            listOf(SystemFolderKind.CHATS, SystemFolderKind.UNREAD, SystemFolderKind.ARCHIVED, SystemFolderKind.GROUPS),
            folders.map { it.systemKind },
        )
        // Each default seeds with its old chip behavior expressed as a rule.
        assertEquals(
            ChatFolderRule(unreadOnly = true, includeMuted = true),
            store.folderRule("acct-a", ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID),
        )
        assertEquals(
            ChatFolderRule(archivedOnly = true, includeMuted = true),
            store.folderRule("acct-a", ChatFolderPreferences.SYSTEM_FOLDER_ARCHIVED_ID),
        )
        assertEquals(
            ChatFolderRule(groupsOnly = true, includeMuted = true),
            store.folderRule("acct-a", ChatFolderPreferences.SYSTEM_FOLDER_GROUPS_ID),
        )
        // Seeding persists: a fresh store instance reads the same state back.
        val reloaded = ChatFolderPreferences(ApplicationProvider.getApplicationContext())
        assertEquals(folders, reloaded.foldersFor("acct-a"))
    }

    @Test
    fun crudRoundTripsAcrossStoreInstances() {
        val created = store.createFolder("acct-a", "Work", "Team chats")
        assertNotNull(created)
        val id = created!!.id
        assertTrue(store.renameFolder("acct-a", id, "Work stuff"))
        assertTrue(store.editFolderDescription("acct-a", id, "All of it"))
        assertTrue(store.setChatInFolder("acct-a", id, "GROUP1", included = true))
        val reloaded = ChatFolderPreferences(ApplicationProvider.getApplicationContext())
        val folder = reloaded.foldersFor("acct-a").first { it.id == id }
        assertEquals("Work stuff", folder.name)
        assertEquals("All of it", folder.description)
        assertEquals(4, folder.order)
        assertEquals(setOf("group1"), reloaded.membershipFor("acct-a", id))
        assertTrue(reloaded.setChatInFolder("acct-a", id, "group1", included = false))
        assertEquals(emptySet<String>(), reloaded.membershipFor("acct-a", id))
        assertTrue(reloaded.deleteFolder("acct-a", id))
        assertTrue(reloaded.foldersFor("acct-a").none { it.id == id })
    }

    @Test
    fun deletingAFolderPurgesItsMembershipAndRuleKeysFromDisk() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val folder = store.createFolder("acct-a", "Work")!!
        store.setChatInFolder("acct-a", folder.id, "g1", included = true)
        store.setFolderRule("acct-a", folder.id, ChatFolderRule(setOf("aa"), unreadOnly = false, includeMuted = true))
        assertTrue(store.deleteFolder("acct-a", folder.id))
        val raw = context.getSharedPreferences("whitenoise.chat_folders", Context.MODE_PRIVATE)
        assertTrue(raw.all.isEmpty())
        val storedKeys = store.secureStore.readAllLocked().keys
        assertTrue(storedKeys.none { it.contains(folder.id) })
    }

    @Test
    fun seededDefaultsRenameRuleEditAndDeletePersistAcrossInstances() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        store.foldersFor("acct-a")
        val unreadId = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        val groupsId = ChatFolderPreferences.SYSTEM_FOLDER_GROUPS_ID
        assertTrue(store.renameFolder("acct-a", unreadId, "Catch up"))
        assertTrue(store.setFolderRule("acct-a", unreadId, ChatFolderRule(unreadOnly = true, keyword = "work")))
        assertTrue(store.deleteFolder("acct-a", groupsId))
        val reloaded = ChatFolderPreferences(context)
        val folders = reloaded.foldersFor("acct-a")
        assertEquals("Catch up", folders.first { it.id == unreadId }.name)
        assertEquals(SystemFolderKind.UNREAD, folders.first { it.id == unreadId }.systemKind)
        assertEquals(ChatFolderRule(unreadOnly = true, keyword = "work"), reloaded.folderRule("acct-a", unreadId))
        assertTrue(folders.none { it.id == groupsId })
    }

    @Test
    fun deletingEveryFolderIsAValidStateThatSurvivesReload() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        store.foldersFor("acct-a").forEach { assertTrue(store.deleteFolder("acct-a", it.id)) }
        assertEquals(emptyList<ChatFolder>(), store.foldersFor("acct-a"))
        // A stored empty list is user intent, not corruption — no reseeding
        // on a fresh instance (a reload/app-update stand-in).
        val reloaded = ChatFolderPreferences(context)
        assertEquals(emptyList<ChatFolder>(), reloaded.foldersFor("acct-a"))
    }

    @Test
    fun restoreDefaultsReAddsOnlyWhatIsMissingAndIsIdempotent() {
        store.foldersFor("acct-a")
        val unreadId = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        assertTrue(store.renameFolder("acct-a", ChatFolderPreferences.SYSTEM_FOLDER_GROUPS_ID, "Teams"))
        assertTrue(store.deleteFolder("acct-a", unreadId))
        assertTrue(store.restoreDefaultFolders("acct-a"))
        val folders = store.foldersFor("acct-a")
        // The restored default re-appears at the end with its default rule;
        // the surviving (renamed) defaults are untouched.
        assertEquals(unreadId, folders.last().id)
        assertEquals(ChatFolderRule(unreadOnly = true, includeMuted = true), store.folderRule("acct-a", unreadId))
        assertEquals("Teams", folders.first { it.systemKind == SystemFolderKind.GROUPS }.name)
        // Nothing missing → nothing to do, and no duplicates ever.
        assertFalse(store.restoreDefaultFolders("acct-a"))
        assertEquals(folders, store.foldersFor("acct-a"))
    }

    @Test
    fun legacyAccountsGainDefaultRulesExactlyOnce() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // Hand-write a pre-rule account: seeded folders on disk, no rule keys,
        // no version stamp — the shape existing installs carry.
        val legacyFolders =
            """[{"id":"system:unread","name":"","description":"","order":0,"systemKind":"UNREAD"},""" +
                """{"id":"system:archived","name":"","description":"","order":1,"systemKind":"ARCHIVED"},""" +
                """{"id":"system:groups","name":"","description":"","order":2,"systemKind":"GROUPS"}]"""
        context
            .getSharedPreferences("whitenoise.chat_folders", Context.MODE_PRIVATE)
            .edit()
            .putString("cf:acct-legacy:folders", legacyFolders)
            .commit()
        val migrated = ChatFolderPreferences(context)
        val unreadId = ChatFolderPreferences.SYSTEM_FOLDER_UNREAD_ID
        migrated.foldersFor("acct-legacy")
        assertEquals(
            ChatFolderRule(unreadOnly = true, includeMuted = true),
            migrated.folderRule("acct-legacy", unreadId),
        )
        // Clearing a seeded rule afterwards is user intent — the one-time
        // backfill must not resurrect it on the next load.
        assertTrue(migrated.setFolderRule("acct-legacy", unreadId, null))
        val reloaded = ChatFolderPreferences(context)
        assertNull(reloaded.folderRule("acct-legacy", unreadId))
    }

    @Test
    fun reorderAssignsPositionsAndKeepsUnmentionedFoldersBehind() {
        val custom = store.createFolder("acct-a", "Family")!!
        assertTrue(store.reorderFolders("acct-a", listOf(custom.id, ChatFolderPreferences.SYSTEM_FOLDER_GROUPS_ID)))
        val ordered = store.foldersFor("acct-a").map { it.id }
        assertEquals(custom.id, ordered[0])
        assertEquals(ChatFolderPreferences.SYSTEM_FOLDER_GROUPS_ID, ordered[1])
        assertEquals(5, ordered.size)
    }

    @Test
    fun rulesStoreAndClearPerFolder() {
        val folder = store.createFolder("acct-a", "VIPs")!!
        val rule =
            ChatFolderRule(
                includeMemberPubkeys = setOf("aa", "bb"),
                unreadOnly = true,
                includeMuted = false,
                keyword = "work",
            )
        assertTrue(store.setFolderRule("acct-a", folder.id, rule))
        assertEquals(rule, store.folderRule("acct-a", folder.id))
        // Rules ride the state flow so folder consumers observe rule edits.
        assertEquals(
            rule,
            store.state.value
                .getValue("acct-a")
                .rules[folder.id],
        )
        assertTrue(store.setFolderRule("acct-a", folder.id, null))
        assertNull(store.folderRule("acct-a", folder.id))
        assertNull(
            store.state.value
                .getValue("acct-a")
                .rules[folder.id],
        )
    }

    @Test
    fun rulesReloadFromDiskAndAbsentFieldsDefaultOff() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val folder = store.createFolder("acct-a", "VIPs")!!
        // A rule persisted with only the member list — newer fields absent.
        store.secureStore.writeAllLocked(mapOf("cf:acct-a:r:${folder.id}" to """{"includeMemberPubkeys":["aa"]}"""))
        val reloaded = ChatFolderPreferences(context)
        assertEquals(
            ChatFolderRule(includeMemberPubkeys = setOf("aa"), unreadOnly = false, includeMuted = false),
            reloaded.folderRule("acct-a", folder.id),
        )
    }

    @Test
    fun attentionCategoriesRoundTripThroughAtomicEditorSaveAndStayAccountLocal() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        store.foldersFor("acct-a")
        val rule = ChatFolderRule(unreadMentionsOnly = true, directChatsOnly = true, pinnedOnly = true)
        val folder = store.commitFolderDraft("acct-a", null, "Mentions", "", emptySet(), rule)!!
        val reloaded = ChatFolderPreferences(context)
        assertEquals(rule, reloaded.folderRule("acct-a", folder.id))
        assertNull(reloaded.folderRule("acct-b", folder.id))
        assertTrue(reloaded.setFolderRule("acct-a", folder.id, ChatFolderRule()))
        assertEquals(ChatFolderRule(), ChatFolderPreferences(context).folderRule("acct-a", folder.id))
    }

    @Test
    fun accountsAreIsolatedAndClearable() {
        val a = store.createFolder("acct-a", "Mine")!!
        store.createFolder("acct-b", "Theirs")
        assertTrue(store.setChatInFolder("acct-a", a.id, "g1", included = true))
        assertTrue(store.clearAllForAccount("acct-a"))
        // acct-a is reseeded fresh (the wipe removed its seed marker too);
        // acct-b is untouched.
        assertTrue(store.foldersFor("acct-a").all { it.systemKind != null })
        assertTrue(store.foldersFor("acct-b").any { it.name == "Theirs" })
    }

    /** Clearing one account commits synchronously, preserves colon-suffixed siblings, and surfaces commit failure. */
    @Test
    fun clearAllForAccountCommitsDurablyAndIsolatesColonBearingAccounts() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val backing = context.getSharedPreferences("whitenoise.chat_folders", Context.MODE_PRIVATE)
        val recorder = CommitRecordingPreferences(backing)
        val durableStore = ChatFolderPreferences(context, preferences = recorder)
        val base = durableStore.createFolder("a", "Base")!!
        val sibling = durableStore.createFolder("a:b", "Sibling")!!
        durableStore.setChatInFolder("a", base.id, "g1", included = true)
        durableStore.setChatInFolder("a:b", sibling.id, "g2", included = true)

        recorder.resetCounts()
        recorder.failCommit = true
        assertFalse(durableStore.clearAllForAccount("a"))
        assertEquals(1, recorder.commits)
        assertEquals(0, recorder.applies)
        assertTrue("a" in durableStore.state.value)
        assertThrows(IllegalStateException::class.java) { durableStore.removeAccounts { it == "a" } }

        recorder.resetCounts()
        recorder.failCommit = false
        assertTrue(durableStore.clearAllForAccount("a"))
        assertEquals(1, recorder.commits)
        assertEquals(0, recorder.applies)
        assertFalse("a" in durableStore.state.value)
        assertTrue(backing.all.keys.none { chatFolderAccountFromKey(it) == "a" })
        assertTrue(durableStore.foldersFor("a:b").any { it.name == "Sibling" })
        assertEquals(setOf("g2"), durableStore.membershipFor("a:b", sibling.id))
    }

    /** Key parsing recovers exact account identifiers across every stored key shape, including colons. */
    @Test
    fun chatFolderAccountFromKeyHandlesAllKeyShapes() {
        assertEquals("acct-a", chatFolderAccountFromKey("cf:acct-a:folders"))
        assertEquals("acct-a", chatFolderAccountFromKey("cf:acct-a:v"))
        assertEquals("acct-a", chatFolderAccountFromKey("cf:acct-a:m:system:chats"))
        assertEquals("acct-a", chatFolderAccountFromKey("cf:acct-a:x:system:unread"))
        assertEquals("acct-a", chatFolderAccountFromKey("cf:acct-a:r:1234-5678"))
        assertEquals("a:b", chatFolderAccountFromKey("cf:a:b:folders"))
        assertEquals("a:b", chatFolderAccountFromKey("cf:a:b:m:system:groups"))
        assertEquals("a:m:c", chatFolderAccountFromKey("cf:a:m:c:r:uuid"))
        assertNull(chatFolderAccountFromKey("cf::folders"))
        assertNull(chatFolderAccountFromKey("other:acct-a:folders"))
    }

    private class CommitRecordingPreferences(
        private val delegate: SharedPreferences,
    ) : SharedPreferences by delegate {
        var commits = 0
        var applies = 0
        var failCommit = false

        fun resetCounts() {
            commits = 0
            applies = 0
        }

        override fun edit(): SharedPreferences.Editor {
            val inner = delegate.edit()
            return object : SharedPreferences.Editor by inner {
                override fun commit(): Boolean {
                    commits++
                    return if (failCommit) false else inner.commit()
                }

                override fun apply() {
                    applies++
                    inner.apply()
                }
            }
        }
    }
}
