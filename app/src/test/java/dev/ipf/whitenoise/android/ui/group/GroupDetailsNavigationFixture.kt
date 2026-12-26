package dev.ipf.whitenoise.android.ui.group

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.ChatNotificationModeFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.GroupRosterLoadState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals

/** Builds the details controller with optional public-identity fixtures. */
internal fun detailsController(
    group: AppGroupRecordFfi,
    extraMembers: Int = 0,
    verifiedRoster: Boolean = false,
    membersOverride: List<AppGroupMemberRecordFfi>? = null,
    identity: GroupDetailsIdentityFixture = GroupDetailsIdentityFixture(),
    appStateOverride: dev.ipf.whitenoise.android.state.WhiteNoiseAppState? = null,
): GroupDetailsTestController {
    val memberNames = identity.memberNames
    val appState = appStateOverride ?: testAppState(memberNames, identity.marmotRuntime)
    val members =
        membersOverride
            ?: (
                defaultDetailsMembers() +
                    ('d'..'z').take(extraMembers).map { detailsMember("member-$it") }
            )
    val controller =
        ConversationController(
            appState = appState,
            initialGroup = group,
            initialMemberSnapshot = GroupMemberSnapshot(members),
            groupRosterReader = { account, groupId ->
                assertEquals(DETAILS_ACCOUNT_REF, account)
                assertEquals(group.groupIdHex, groupId)
                GroupRosterFfi(
                    groupIdHex = groupId,
                    members =
                        members.map { member ->
                            GroupMemberDetailsFfi(
                                memberIdHex = member.memberIdHex,
                                account = member.account,
                                local = member.local,
                                isAdmin = member.memberIdHex in group.admins,
                                isSelf = member.memberIdHex == DETAILS_SELF_HEX,
                                npub = "npub-${member.memberIdHex}",
                                displayName = memberNames[member.memberIdHex],
                            )
                        },
                    epoch = 1uL,
                    rosterRevision = 1uL,
                    selfMembership = group.selfMembership,
                    memberCount = members.size.toUInt(),
                    lifecycleState = GroupLifecycleStateFfi.STABLE,
                )
            },
        )
    if (verifiedRoster) {
        // A cached opening snapshot does not grant authoritative roster access.
        runBlocking { controller.retryMembers() }
        assertEquals(GroupRosterLoadState.READY, controller.memberRosterState)
    }
    return GroupDetailsTestController(appState, controller)
}

/** Builds a native group record fixture with the given identity, role, lifecycle and configured relays. */
internal fun detailsGroup(
    groupId: String = "group-a",
    name: String = DETAILS_GROUP_NAME,
    admin: Boolean = true,
    pendingConfirmation: Boolean = false,
    disbanded: Boolean = false,
    relays: List<String> = emptyList(),
): AppGroupRecordFfi =
    UiOtherFixtures.groupRecord(groupId, "nostr-$groupId").copy(
        name = name,
        admins = if (admin) listOf(DETAILS_SELF_HEX) else listOf("member-b"),
        relays = relays,
        encryptedMedia = encryptedMedia(),
        pendingConfirmation = pendingConfirmation,
        disbanded = disbanded,
    )

private fun encryptedMedia(): AppGroupEncryptedMediaComponentFfi =
    UiOtherFixtures.encryptedMedia(
        "https://blossom.primal.net",
    )

internal fun detailsMember(
    memberId: String,
    local: Boolean = false,
): AppGroupMemberRecordFfi =
    AppGroupMemberRecordFfi(
        memberIdHex = memberId,
        account = if (local) DETAILS_ACCOUNT_REF else null,
        local = local,
    )

/** Builds an app state for the self account with the given member names and optional runtime. */
private fun testAppState(
    memberNames: Map<String, String> = emptyMap(),
    marmotRuntime: dev.ipf.whitenoise.android.state.AppMarmotRuntime? = null,
): WhiteNoiseAppState =
    WhiteNoiseAppState(
        context = ApplicationProvider.getApplicationContext(),
        draftStore = DraftStore(UiOtherFixtures.NoDrafts),
        accountIdHexResolver = { DETAILS_SELF_HEX },
        accounts = listOf(UiOtherFixtures.account(DETAILS_ACCOUNT_REF, DETAILS_SELF_HEX)),
        activeAccountRef = DETAILS_ACCOUNT_REF,
        initialMarmotRuntime = marmotRuntime,
        profileReader = { hex ->
            memberNames[hex]?.let { dev.ipf.marmotkit.UserProfileMetadataFfi(it, null, null, null, null, null, null) }
        },
    )

internal data class GroupDetailsTestController(
    val appState: WhiteNoiseAppState,
    val controller: ConversationController,
)

internal const val DETAILS_ACCOUNT_REF = "account-a"
internal const val DETAILS_SELF_HEX = "self-a"
internal const val DETAILS_GROUP_NAME = "Weekend hikers"
internal const val DETAILS_RELAY_A = "wss://relay.example.com"
internal const val DETAILS_RELAY_B = "wss://second.example.org"

/** Optional public-identity and native-runtime fixtures for the real details-screen tests. */
internal data class GroupDetailsIdentityFixture(
    val memberNames: Map<String, String> = emptyMap(),
    val marmotRuntime: dev.ipf.whitenoise.android.state.AppMarmotRuntime? = null,
)

/** Rejects the requested promotion so the UI test can prove no demotion or leave follows failure. */
internal fun rejectingGroupAdminRuntime(
    mutations: MutableList<String>,
    nativeCalls: MutableList<String>,
    promotionTargets: MutableList<String>,
): dev.ipf.whitenoise.android.state.AppMarmotRuntime {
    val native =
        java.lang.reflect.Proxy.newProxyInstance(
            dev.ipf.marmotkit.MarmotInterface::class.java.classLoader,
            arrayOf(dev.ipf.marmotkit.MarmotInterface::class.java),
        ) { _, method, arguments ->
            nativeCalls += method.name
            when (method.name.substringBefore('-')) {
                "groupMembers" -> defaultDetailsMembers()
                "npub" -> null
                "recordHostTiming" -> dev.ipf.marmotkit.ProductRecordResultFfi.IGNORED_DISABLED
                "promoteAdminDetailed", "selfDemoteAdminDetailed", "leaveGroup" -> {
                    if (method.name.substringBefore('-') == "promoteAdminDetailed") {
                        promotionTargets += arguments?.get(2).toString()
                    }
                    mutations += method.name.substringBefore('-')
                    error("Native mutation deliberately rejected by the test fixture")
                }
                else -> error("Unexpected native call: ${method.name}")
            }
        } as dev.ipf.marmotkit.MarmotInterface
    return dev.ipf.whitenoise.android.state
        .AppMarmotRuntime("test", native)
}

/** A disposed UI node rejects the saved semantics action before invoking application code. */
internal fun invokeDetachedReviewClick(action: () -> Boolean) {
    try {
        action()
    } catch (failure: IllegalStateException) {
        if (failure.message != "Cannot read CompositionLocal because the Modifier node is not currently attached.") {
            throw failure
        }
    }
}

/**
 * Reuses the same controller, group and account fixture for independently selected notification tests, with MDK
 * holding [mode] for the chat until a test writes another.
 */
internal fun notificationControlsFixture(mode: ChatNotificationModeFfi = ChatNotificationModeFfi.ALL) =
    detailsController(detailsGroup(), identity = GroupDetailsIdentityFixture(marmotRuntime = chatModeRuntime(mode)))

/**
 * Answers MDK's per-chat notification settings and mode writes like an unmuted chat that starts at [initial]; every
 * other native call fails.
 */
private fun chatModeRuntime(initial: ChatNotificationModeFfi): dev.ipf.whitenoise.android.state.AppMarmotRuntime {
    var mode = initial
    val native =
        java.lang.reflect.Proxy.newProxyInstance(
            dev.ipf.marmotkit.MarmotInterface::class.java.classLoader,
            arrayOf(dev.ipf.marmotkit.MarmotInterface::class.java),
        ) { proxy, method, args ->
            fun settings() =
                dev.ipf.marmotkit.ChatNotificationSettingsFfi(
                    args!![0] as String,
                    args[0] as String,
                    args[1] as String,
                    false,
                    null,
                    0L,
                    mode,
                )
            when (method.name.substringBefore('-')) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "ChatModeRuntime"
                "npub" -> null
                "recordHostTiming" -> dev.ipf.marmotkit.ProductRecordResultFfi.IGNORED_DISABLED
                "chatNotificationSettings" -> settings()
                "setChatNotificationMode" -> {
                    mode = args!![2] as ChatNotificationModeFfi
                    settings()
                }
                else -> error("Read unavailable in notification controls fixture: ${method.name}")
            }
        } as dev.ipf.marmotkit.MarmotInterface
    return dev.ipf.whitenoise.android.state
        .AppMarmotRuntime("chat-mode-test", native)
}

/** Details with one shared document, so its Shared in chat section renders. */
internal fun sharedDocumentIdentity() = GroupDetailsIdentityFixture(marmotRuntime = documentHistoryRuntime())

/** Keep the real Documents route mounted over one indexed document; every other native read fails. */
internal fun documentHistoryRuntime(): dev.ipf.whitenoise.android.state.AppMarmotRuntime {
    val native =
        java.lang.reflect.Proxy.newProxyInstance(
            dev.ipf.marmotkit.MarmotInterface::class.java.classLoader,
            arrayOf(dev.ipf.marmotkit.MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "equals" -> proxy === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "UnavailableAttachmentRuntime"
                "npub" -> null
                "recordHostTiming" -> dev.ipf.marmotkit.ProductRecordResultFfi.IGNORED_DISABLED
                else -> error("Read unavailable in Documents header fixture: ${method.name}")
            }
        } as dev.ipf.marmotkit.MarmotInterface
    val history =
        dev.ipf.whitenoise.android.ui.medialibrary.GroupAttachmentFixture(
            listOf(
                dev.ipf.whitenoise.android.ui.medialibrary
                    .historyEntry(1, category = dev.ipf.marmotkit.AttachmentCategoryFfi.FILE),
            ),
        )
    val runtime =
        object : dev.ipf.marmotkit.MarmotInterface by native {
            override suspend fun attachmentHistoryPage(
                account: String,
                groupIdHex: String,
                limit: UInt,
                cursor: dev.ipf.marmotkit.AttachmentHistoryCursor?,
            ): dev.ipf.marmotkit.AttachmentPageReadFfi = history.page(cursor)

            override suspend fun attachmentHistoryVersion(
                account: String,
                groupIdHex: String,
            ): dev.ipf.marmotkit.AttachmentHistoryVersion = history.version()
        }
    return dev.ipf.whitenoise.android.state
        .AppMarmotRuntime("documents-test", runtime)
}

private fun defaultDetailsMembers() =
    listOf(
        detailsMember(DETAILS_SELF_HEX, local = true),
        detailsMember("member-b"),
        detailsMember("member-c"),
    )
