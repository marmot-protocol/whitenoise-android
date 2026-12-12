package dev.ipf.whitenoise.android.state

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.SmartFolderFilter.Condition
import dev.ipf.whitenoise.android.state.SmartFolderFilter.Group
import dev.ipf.whitenoise.android.ui.settings.quickFolderFields
import dev.ipf.whitenoise.android.ui.settings.quickMode
import dev.ipf.whitenoise.android.ui.settings.resetQuickFilters
import dev.ipf.whitenoise.android.ui.settings.sameQuickFilterPayload
import dev.ipf.whitenoise.android.ui.settings.supportsQuickFilters
import dev.ipf.whitenoise.android.ui.settings.toggleQuickFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SmartFolderCodecTest {
    private val tree =
        Group(
            children =
                listOf(
                    Condition(FolderField.UNREAD, FolderMode.NONE),
                    Group(
                        all = false,
                        not = true,
                        children =
                            listOf(
                                Condition(FolderField.PARTICIPANTS, FolderMode.EXCLUDES, setOf("a".repeat(64))),
                                Condition(FolderField.TITLE, FolderMode.CONTAINS, setOf("Release")),
                            ),
                    ),
                ),
        )

    @Test fun versionedRoundTripAndUnknownVersionsFailClosed() {
        val raw = SmartFolderCodec.encode(tree)
        assertEquals(tree, SmartFolderCodec.decode(raw))
        assertNull(SmartFolderCodec.decode(raw.replace("\"version\":1", "\"version\":99")))
        assertNull(SmartFolderCodec.decode("{"))
    }

    @Test fun boundsAndInvalidCombinationsAreRejectedWithoutTruncation() {
        val leaf = Condition(FolderField.UNREAD)
        assertFalse(SmartFolderCodec.valid(Group(children = List(64) { leaf })))
        var nested = Group(children = listOf(leaf))
        repeat(5) { nested = Group(children = listOf(nested)) }
        assertFalse(SmartFolderCodec.valid(nested))
        val badMode = Condition(FolderField.UNREAD, FolderMode.CONTAINS)
        assertFalse(SmartFolderCodec.valid(Group(children = listOf(badMode))))
        val longTitle = Condition(FolderField.TITLE, FolderMode.CONTAINS, setOf("x".repeat(257)))
        assertFalse(SmartFolderCodec.valid(Group(children = listOf(longTitle))))
        assertTrue(SmartFolderCodec.valid(Group()))
        assertFalse(SmartFolderCodec.valid(Group(children = listOf(Group()))))
    }

    @Test fun pairedPredicatesRoundTripEveryModeAndRetainUneditedOrder() {
        val accepted = Condition(FolderField.ACCEPTED)
        val archived = Condition(FolderField.ARCHIVED, FolderMode.NONE)
        var root = Group(children = listOf(archived, accepted))
        quickFolderFields.forEach { field ->
            val positive = if (field == FolderField.TYPE) FolderMode.DIRECT else FolderMode.PRESENT
            val negative = if (field == FolderField.TYPE) FolderMode.GROUP else FolderMode.NONE
            root = root.toggleQuickFilter(field, positive)
            assertEquals(root, SmartFolderCodec.decode(SmartFolderCodec.encode(root)))
            assertEquals(positive, root.quickMode(field))
            root = root.toggleQuickFilter(field, negative)
            assertEquals(root, SmartFolderCodec.decode(SmartFolderCodec.encode(root)))
            root = root.toggleQuickFilter(field, negative)
            assertNull(root.quickMode(field))
        }
        assertEquals(listOf(accepted), root.children)
        val withUnread =
            Group(children = listOf(archived, accepted)).toggleQuickFilter(FolderField.UNREAD, FolderMode.PRESENT)
        assertEquals(listOf(archived, accepted), withUnread.children.take(2))
        assertEquals(listOf(accepted), withUnread.resetQuickFilters().children)
    }

    @Test fun unsupportedAndRepeatedTreesRejectQuickEditsWithoutChangingTheirEncoding() {
        val unread = Condition(FolderField.UNREAD)
        val roots =
            listOf(
                tree,
                Group(all = false, children = listOf(unread)),
                Group(not = true, children = listOf(unread)),
                Group(children = listOf(unread, unread.copy(mode = FolderMode.NONE))),
                Group(children = listOf(unread.copy(not = true))),
                Group(children = listOf(unread.copy(mode = FolderMode.DIRECT))),
                Group(children = listOf(Condition(FolderField.TYPE, FolderMode.NONE))),
                Group(children = listOf(Condition(FolderField.ACCEPTED, FolderMode.GROUP))),
                Group(children = listOf(Condition(FolderField.TITLE, FolderMode.CONTAINS, setOf("team")))),
            )
        roots.forEach { root ->
            val encoded = SmartFolderCodec.encode(root)
            assertFalse(root.supportsQuickFilters())
            assertEquals(encoded, SmartFolderCodec.encode(root.toggleQuickFilter(FolderField.UNREAD, FolderMode.NONE)))
            assertEquals(encoded, SmartFolderCodec.encode(root.resetQuickFilters()))
        }
        val empty = Group()
        assertEquals(empty, empty.toggleQuickFilter(FolderField.UNREAD, FolderMode.DIRECT))
        assertEquals(empty, empty.toggleQuickFilter(FolderField.ACCEPTED, FolderMode.PRESENT))
    }

    @Test fun quickPayloadsCompareWithoutConditionOrder() {
        val archived = Condition(FolderField.ARCHIVED, FolderMode.NONE)
        val accepted = Condition(FolderField.ACCEPTED)
        val saved = SmartFolderCodec.encode(Group(children = listOf(archived, accepted)))
        val reordered = SmartFolderCodec.encode(Group(children = listOf(accepted, archived)))
        assertTrue(sameQuickFilterPayload(saved, reordered))
        assertTrue(sameQuickFilterPayload(null, null))
        assertFalse(sameQuickFilterPayload(saved, null))
        val other = archived.copy(mode = FolderMode.PRESENT)
        val changed = SmartFolderCodec.encode(Group(children = listOf(accepted, other)))
        assertFalse(sameQuickFilterPayload(saved, changed))
        val any = Group(all = false, children = listOf(archived, accepted))
        val anyReordered = any.copy(children = listOf(accepted, archived))
        assertFalse(sameQuickFilterPayload(SmartFolderCodec.encode(any), SmartFolderCodec.encode(anyReordered)))
    }

    @Test fun atomicCommitReloadAccountIsolationAndUnsupportedPayloadPreservation() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val prefs = app.getSharedPreferences("smart-folder-codec-test", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val store = ChatFolderPreferences(app, prefs)
        store.foldersFor("account-a")
        val raw = SmartFolderCodec.encode(tree)
        val rule = ChatFolderRule(smartFilter = raw)
        val folder = store.commitFolderDraft("account-a", null, "Agents", "", setOf("manual"), rule)!!
        assertEquals(rule, ChatFolderPreferences(app, prefs).folderRule("account-a", folder.id))
        assertNull(store.folderRule("account-b", folder.id))
        val future = raw.replace("\"version\":1", "\"version\":99")
        assertNotNull(
            store.commitFolderDraft(
                "account-a",
                folder.id,
                "Agents renamed",
                "",
                setOf("manual"),
                rule.copy(smartFilter = future),
            ),
        )
        assertEquals(future, ChatFolderPreferences(app, prefs).folderRule("account-a", folder.id)?.smartFilter)
    }
}
