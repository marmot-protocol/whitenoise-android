package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.ChatListConditionFfi.DIRECT
import dev.ipf.marmotkit.ChatListConditionFfi.MENTION
import dev.ipf.marmotkit.ChatListConditionFfi.PINNED
import dev.ipf.marmotkit.ChatListConditionFfi.UNREAD
import dev.ipf.marmotkit.ChatListFilterNodeFfi
import dev.ipf.marmotkit.ChatListViewFfi
import dev.ipf.whitenoise.android.state.SmartFolderFilter.Condition
import dev.ipf.whitenoise.android.state.SmartFolderFilter.Group
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatFolderQueryTest {
    @Test fun chatsDefaultMatchesEveryActiveChat() {
        val query = query(ChatFolderPreferences.defaultRuleFor(SystemFolderKind.CHATS))
        assertEquals(listOf(ChatListViewFfi.CHATS), query.views)
        assertEquals("All[Any[All[]]]", query.render())
        assertTrue(query.wholeView)
    }

    @Test fun categoryDefaultsSelectTheirCategory() {
        val unread = ChatFolderPreferences.defaultRuleFor(SystemFolderKind.UNREAD)
        assertEquals(mutedSuffix("All[Any[All[UNREAD", unread), query(unread).render())
        val groups = ChatFolderPreferences.defaultRuleFor(SystemFolderKind.GROUPS)
        assertEquals(mutedSuffix("All[Any[All[Not[DIRECT]", groups), query(groups).render())
        val archived = query(ChatFolderPreferences.defaultRuleFor(SystemFolderKind.ARCHIVED))
        assertEquals(listOf(ChatListViewFfi.ARCHIVED), archived.views)
    }

    @Test fun eachLegacyCategoryMapsToItsCondition() {
        mapOf(
            ChatFolderRule(unreadOnly = true, includeMuted = true) to UNREAD,
            ChatFolderRule(unreadMentionsOnly = true, includeMuted = true) to MENTION,
            ChatFolderRule(pinnedOnly = true, includeMuted = true) to PINNED,
            ChatFolderRule(groupsOnly = true, includeMuted = true) to "Not[DIRECT]",
            ChatFolderRule(directChatsOnly = true, includeMuted = true) to DIRECT,
        ).forEach { (rule, condition) -> assertEquals("All[Any[All[$condition]]]", query(rule).render()) }
        val both = ChatFolderRule(unreadOnly = true, groupsOnly = true, includeMuted = true)
        assertEquals("All[Any[All[UNREAD, Not[DIRECT]]]]", query(both).render())
    }

    @Test fun keywordAndMutedNarrowTheRule() {
        val rule = ChatFolderRule(keyword = "  Family ", unreadOnly = true)
        assertEquals("All[Any[All[Text(Family), UNREAD, Not[MUTED]]]]", query(rule).render())
    }

    @Test fun emptyRuleIsManualOnly() {
        assertEquals("All[Any[]]", query(ChatFolderRule()).render())
        assertEquals("All[Any[Ids(aa)]]", chatFolderQuery(null, setOf("AA"), emptySet())!!.render())
    }

    @Test fun manualMembersAndExclusionsWrapTheRule() {
        val rule = ChatFolderRule(groupsOnly = true, includeMuted = true)
        val query = chatFolderQuery(rule, setOf("BB", "aa"), setOf("CC"))!!
        assertEquals(listOf(ChatListViewFfi.CHATS), query.views)
        assertEquals("All[Not[Ids(cc)], Any[Ids(aa,bb), All[Not[DIRECT]]]]", query.render())
    }

    @Test fun ruleReadsItsSideOnly() {
        assertEquals(listOf(ChatListViewFfi.CHATS), query(ChatFolderRule(pinnedOnly = true)).views)
        assertEquals(listOf(ChatListViewFfi.ARCHIVED), query(ChatFolderRule(archivedOnly = true)).views)
    }

    @Test fun unreadNarrowingMustFitTheLimits() {
        val deepest =
            (0 until 3).fold<Int, SmartFolderFilter>(Condition(FolderField.MUTED, not = true)) { inner, _ ->
                Group(children = listOf(inner))
            }
        assertNull(local(ChatFolderRule(smartFilter = SmartFolderCodec.encode(Group(children = listOf(deepest))))))
    }

    @Test fun participantRulesStayLocal() {
        assertNull(local(ChatFolderRule(includeMemberPubkeys = setOf("a".repeat(64)))))
        val participants = Condition(FolderField.PARTICIPANTS, FolderMode.ANY_OF, setOf("b".repeat(64)))
        val smart = Group(children = listOf(participants))
        assertNull(local(ChatFolderRule(smartFilter = SmartFolderCodec.encode(smart))))
    }

    @Test fun oversizedFoldersStayLocal() {
        val ids = (0 until 501).map { "%064x".format(it) }.toSet()
        assertNull(chatFolderQuery(ChatFolderRule(), ids, emptySet()))
    }

    @Test fun advancedFieldsMapToNativeNodes() {
        mapOf(
            FolderField.UNREAD to "UNREAD",
            FolderField.MENTIONS to "MENTION",
            FolderField.MUTED to "MUTED",
            FolderField.PINNED to "PINNED",
            FolderField.ARCHIVED to "ARCHIVED",
            FolderField.DRAFT to "HAS_DRAFT",
            FolderField.PENDING_SEND to "PENDING_SEND",
            FolderField.ACCEPTED to "All[Not[PENDING_INVITE], Not[LEFT], Not[PENDING_LEAVE], Not[DISBANDING]]",
        ).forEach { (field, node) ->
            val query = smart(Condition(field))
            assertEquals(listOf(ChatListViewFfi.CHATS, ChatListViewFfi.ARCHIVED), query.views)
            assertEquals("All[Any[All[$node]]]", query.render())
        }
        assertEquals("All[Any[All[Not[UNREAD]]]]", smart(Condition(FolderField.UNREAD, FolderMode.NONE)).render())
        assertEquals("All[Any[All[Not[PINNED]]]]", smart(Condition(FolderField.PINNED, not = true)).render())
        assertEquals("All[Any[All[DIRECT]]]", smart(Condition(FolderField.TYPE, FolderMode.DIRECT)).render())
        val titled = Group(children = listOf(Condition(FolderField.TITLE, FolderMode.CONTAINS, setOf("work"))))
        val titleRule = ChatFolderRule(smartFilter = SmartFolderCodec.encode(titled))
        assertNull("a title-only match stays on loaded rows", local(titleRule))
    }

    @Test fun advancedGroupsKeepTheirShape() {
        val children = listOf(FolderField.MUTED, FolderField.DRAFT).map(::Condition)
        val nested = Group(all = false, not = true, children = children)
        assertEquals("All[Any[All[Not[Any[MUTED, HAS_DRAFT]]]]]", smart(nested).render())
        val root = Group(children = listOf(Group(not = true)))
        assertEquals("All[Any[]]", query(ChatFolderRule(smartFilter = SmartFolderCodec.encode(root))).render())
    }

    @Test fun unreadNarrowsTheWholeFolder() {
        val query = chatFolderQuery(ChatFolderRule(pinnedOnly = true, includeMuted = true), setOf("aa"), emptySet())!!
        assertEquals("All[All[Any[Ids(aa), All[PINNED]]], UNREAD]", query.unread().render())
    }

    @Test fun childrenFollowTheirParents() {
        val query = chatFolderQuery(ChatFolderRule(keyword = "a", pinnedOnly = true), setOf("aa"), setOf("bb"))!!
        query.filter.forEachIndexed { index, node -> children(node).forEach { assertTrue(it.toInt() > index) } }
    }

    private fun local(rule: ChatFolderRule): ChatFolderQuery? = chatFolderQuery(rule, emptySet(), emptySet())

    private fun query(rule: ChatFolderRule): ChatFolderQuery = requireNotNull(local(rule))

    private fun smart(condition: SmartFolderFilter): ChatFolderQuery =
        query(ChatFolderRule(smartFilter = SmartFolderCodec.encode(Group(children = listOf(condition)))))

    private fun mutedSuffix(
        prefix: String,
        rule: ChatFolderRule,
    ): String = prefix + (if (rule.includeMuted) "" else ", Not[MUTED]") + "]]]"

    private fun children(node: ChatListFilterNodeFfi): List<UInt> =
        when (node) {
            is ChatListFilterNodeFfi.All -> node.children
            is ChatListFilterNodeFfi.Any -> node.children
            is ChatListFilterNodeFfi.Not -> listOf(node.child)
            else -> emptyList()
        }

    private fun ChatFolderQuery.render(index: Int = 0): String =
        when (val node = filter[index]) {
            is ChatListFilterNodeFfi.All -> "All[${node.children.joinToString { render(it.toInt()) }}]"
            is ChatListFilterNodeFfi.Any -> "Any[${node.children.joinToString { render(it.toInt()) }}]"
            is ChatListFilterNodeFfi.Not -> "Not[${render(node.child.toInt())}]"
            is ChatListFilterNodeFfi.Condition -> node.condition.name
            is ChatListFilterNodeFfi.GroupIds -> "Ids(${node.groupIds.joinToString(",")})"
            is ChatListFilterNodeFfi.Text -> "Text(${node.text})"
            is ChatListFilterNodeFfi.MessageText -> "MessageText(${node.text})"
        }
}
