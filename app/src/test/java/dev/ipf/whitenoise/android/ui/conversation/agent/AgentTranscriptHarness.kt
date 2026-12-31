package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.GroupMemberDetailsFfi
import dev.ipf.marmotkit.GroupRosterFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NoOpDraftPersistence
import dev.ipf.whitenoise.android.state.RuntimeEventStream
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.openRuntimeEventStream
import dev.ipf.whitenoise.android.ui.conversation.conversationTestGroup
import kotlinx.coroutines.runBlocking

/** An account, the agent's profile name and a verified roster for transcript screenshots. */
internal class AgentTranscriptHarness {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    /**
     * An app state signed in as the viewer, with display names warmed for the agent and another member, reading native
     * data from [marmot] when given. [moreNames] are the warmed display names of more members by key, and the names in
     * [stored] are on the device but not loaded.
     */
    fun appState(
        agentName: String,
        marmot: MarmotInterface? = null,
        moreNames: Map<String, String> = emptyMap(),
        stored: Map<String, String> = emptyMap(),
    ): WhiteNoiseAppState {
        val names = mapOf(AgentRecordingFixtures.AGENT_ID to agentName, OTHER_ID to "Jeff") + moreNames
        val state =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoOpDraftPersistence),
                accountIdHexResolver = { it },
                accounts =
                    listOf(
                        AccountSummaryFfi(
                            label = ACCOUNT_REF,
                            accountIdHex = AgentRecordingFixtures.VIEWER_ID,
                            localSigning = true,
                            externalSigning = false,
                            signedOut = false,
                            running = true,
                            unlinked = false,
                        ),
                    ),
                activeAccountRef = ACCOUNT_REF,
                profileDisplayNameReader = { id -> names[id] ?: stored[id] },
                initialMarmotRuntime = marmot?.let { AppMarmotRuntime("test", it) },
            )
        state.runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT_REF)
        runBlocking { state.warmProfilePresentationsBlocking(names.keys.toList()) }
        return state
    }

    /**
     * A chat with the agent alone, or a group where another person is present too. A [direct] chat with the agent alone
     * is unnamed, so it presents as a direct message. [moreAgents] are members as well, and runtime changes come from
     * [events] when given. A [started] controller reads its messages from the app state's subscriptions at once.
     */
    fun controller(
        appState: WhiteNoiseAppState,
        group: Boolean,
        direct: Boolean = false,
        moreAgents: List<String> = emptyList(),
        events: (() -> RuntimeEventStream)? = null,
        started: Boolean = false,
    ): ConversationController {
        val memberIds =
            listOf(AgentRecordingFixtures.VIEWER_ID, AgentRecordingFixtures.AGENT_ID) +
                listOfNotNull(OTHER_ID.takeIf { group }) + moreAgents
        val controller =
            ConversationController(
                appState = appState,
                initialGroup =
                    group(
                        when {
                            group -> "whitenoise-android"
                            direct -> ""
                            else -> "Agent"
                        },
                    ),
                groupRosterReader = { _, _ -> roster(memberIds.map(::member)) },
                runtimeEventStreamOpener = { events?.invoke() ?: appState.openRuntimeEventStream() },
                startOnConstruction = started,
            )
        runBlocking { controller.retryMembers() }
        return controller
    }

    /** A stable roster for the test group holding [members]. */
    private fun roster(members: List<GroupMemberDetailsFfi>) =
        GroupRosterFfi(
            groupIdHex = AgentRecordingFixtures.GROUP_ID,
            members = members,
            epoch = 1uL,
            rosterRevision = members.size.toULong(),
            selfMembership = SelfMembershipFfi.MEMBER,
            memberCount = members.size.toUInt(),
            lifecycleState = GroupLifecycleStateFfi.STABLE,
        )

    /** A roster member that is local and an admin only when it is the viewer. */
    private fun member(id: String): GroupMemberDetailsFfi {
        val local = id == AgentRecordingFixtures.VIEWER_ID
        return GroupMemberDetailsFfi(
            memberIdHex = id,
            account = ACCOUNT_REF.takeIf { local },
            local = local,
            isAdmin = local,
            isSelf = local,
            npub = "npub-$id",
            displayName = null,
        )
    }

    /** A legacy-profile group record named [name] with encrypted media configured. */
    private fun group(name: String) =
        conversationTestGroup(
            groupId = AgentRecordingFixtures.GROUP_ID,
            name = name,
            adminId = AgentRecordingFixtures.VIEWER_ID,
        )

    private companion object {
        const val ACCOUNT_REF = "alice"
        val OTHER_ID = "33".repeat(32)
    }
}
