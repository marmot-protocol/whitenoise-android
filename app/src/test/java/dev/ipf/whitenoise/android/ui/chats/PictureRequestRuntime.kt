package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupConversationSnapshotFfi
import dev.ipf.marmotkit.GroupInviteDeclineResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.PollVoteFfi
import dev.ipf.marmotkit.PollVotePageFfi
import dev.ipf.marmotkit.TimelineUserReactionFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.failSuspendedNativeCall
import dev.ipf.whitenoise.android.state.testGroupMutationResult
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

/**
 * The native side of [InvitedProfileFixture]: it records every call that makes MDK contact a picture's host, answers
 * the reads that lists of people need with one entry from the inviter, and fails any other call as a runtime that is
 * not started does.
 */
internal class PictureRequestRuntime {
    /** The background work of the app, which knows the calls that keep a thread until the test answers them. */
    val workers = PictureWorkers()

    /** The picture downloads MDK was asked for. */
    val requests = CopyOnWriteArrayList<String>()

    /** The group as MDK stores it, which a decline and every leave read. MDK knows no such group while it is null. */
    var group: AppGroupRecordFfi? = null

    /** Whether the user is the only one left in the group, so leaving it is a local deletion. */
    var soleMember = false

    /** The chat as MDK's list reports it, which every way of leaving reads before or after the change. */
    var row: suspend () -> ChatListRowFfi? = { null }

    /** How often a page read the group's details from MDK. */
    val detailsReads = AtomicInteger()

    /** What MDK does with a request to leave, for a test that holds it open or lets it fail. */
    var leave: suspend () -> Unit = {}

    /** What MDK does with a request to stay after all. */
    var cancelLeave: suspend () -> Unit = {}

    val runtime = AppMarmotRuntime("picture-requests", native())

    /** Answers one native call. */
    private fun native(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (val call = method.name.substringBefore('-')) {
                "toString" -> "PictureRequestRuntime"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> {
                    val answer = downloads[call] ?: reads[call] ?: departures[call]
                    requireNotNull(answer) { "Marmot is not initialized" }(args)
                }
            }
        } as MarmotInterface

    /** The calls that make MDK contact a picture's host. */
    private val downloads: Map<String, (Array<out Any?>?) -> Any?> =
        mapOf(
            "requestAvatarAssets" to { _ -> requests.add(STORED_PICTURE_REQUEST).let { } },
            "downloadGroupBlossomImage" to { _ ->
                requests += GROUP_IMAGE_REQUEST
                error("the group image host is not reachable")
            },
        )

    /** The reads that screens fill their lists with. */
    private val reads: Map<String, (Array<out Any?>?) -> Any?> =
        mapOf(
            "readAvatarAssets" to { _ -> emptyList<AvatarBytesFfi>() },
            "pollVotes" to { _ -> PollVotePageFfi(listOf(PollVoteFfi(INVITER, listOf(POLL_OPTION), 1uL)), false) },
            "messageReactions" to { args ->
                val message = checkNotNull(args)[2] as String
                listOf(TimelineUserReactionFfi("66".repeat(32), message, INVITER, "👍", 1uL))
            },
            "groupDetails" to { args ->
                val details = testGroupMutationResult(members, emptyList(), ACCOUNT, ACCOUNT_REF).details
                group?.let { details.copy(group = it) }
                    ?: failSuspendedNativeCall(args, MarmotKitException.UnknownGroup(checkNotNull(args)[1] as String))
            },
            "groupConversationSnapshot" to { _ ->
                val answer = testGroupMutationResult(members, listOf(ACCOUNT), ACCOUNT, ACCOUNT_REF)
                val details = answer.details.copy(group = checkNotNull(group).copy(admins = listOf(ACCOUNT)))
                detailsReads.incrementAndGet()
                GroupConversationSnapshotFfi(details, answer.managementState)
            },
            "groupMembers" to { _ ->
                members.map { AppGroupMemberRecordFfi(it, account = null, local = it == ACCOUNT) }
            },
            "listMedia" to { _ -> emptyList<Any>() },
            "chatListRow" to { args -> answered(args) { row() } },
            "existingDirectConversation" to { _ -> null },
        )

    /** The ways out of a chat, or into Archived. */
    private val departures: Map<String, (Array<out Any?>?) -> Any?> =
        mapOf(
            "leaveGroup" to { args -> answered(args) { leave().let { settled.summary } } },
            "cancelLeave" to { args -> answered(args) { cancelLeave() } },
            "setGroupArchived" to { args ->
                answered(args) { checkNotNull(group).copy(archived = checkNotNull(args)[2] as Boolean) }
            },
            "deleteGroupLocal" to { args -> answered(args) { forget() } },
            "forgetGroupLocal" to { args -> answered(args) { forget().let { true } } },
            "declineGroupInvite" to { _ ->
                testGroupMutationResult(listOf(INVITER), emptyList()).let {
                    GroupInviteDeclineResultFfi(it.details.group, it.summary)
                }
            },
        )

    /** Someone else is still in the group, unless the user is its [soleMember]. */
    private val members get() = listOfNotNull(ACCOUNT, INVITER.takeUnless { soleMember })

    /** MDK deletes the group on this device, so it has neither a record nor a row any more. */
    private fun forget() {
        group = null
        row = { null }
    }

    /**
     * Runs [answer] as the body of a proxied call, so it may wait or fail like the native one. A native call that does
     * not suspend blocks its caller's thread meanwhile.
     */
    private fun answered(
        arguments: Array<out Any?>?,
        answer: suspend () -> Any?,
    ): Any? {
        @Suppress("UNCHECKED_CAST")
        val caller = arguments?.lastOrNull() as? Continuation<Any?> ?: return workers.keepThreadFor(answer)
        return answer.startCoroutineUninterceptedOrReturn(caller)
    }

    companion object {
        /** A change MDK made and published. */
        private val settled = testGroupMutationResult(emptyList(), emptyList())

        /** MDK was asked to download the picture it selected for a chat or person. */
        const val STORED_PICTURE_REQUEST = "requestAvatarAssets"

        /** MDK was asked to download a group's encrypted image. */
        const val GROUP_IMAGE_REQUEST = "downloadGroupBlossomImage"

        /** The option of [ChatPicturePlace]'s poll that the inviter chose. */
        const val POLL_OPTION = "soup"
    }
}
