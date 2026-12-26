package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.marmotkit.ChatListRowFfi
import dev.ipf.marmotkit.GroupInviteDeclineResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PollVoteFfi
import dev.ipf.marmotkit.PollVotePageFfi
import dev.ipf.marmotkit.TimelineUserReactionFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.testGroupMutationResult
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn

/**
 * The native side of [InvitedProfileFixture]: it records every call that makes MDK contact a picture's host, answers
 * the reads that lists of people need with one entry from the inviter, and fails any other call as a runtime that is
 * not started does.
 */
internal class PictureRequestRuntime {
    /** The picture downloads MDK was asked for. */
    val requests = CopyOnWriteArrayList<String>()

    /** The group as MDK stores it, for a decline that asks whether the invitation still stands. */
    var group: AppGroupRecordFfi? = null

    /** The chat as MDK's list reports it, which every way of leaving reads before or after the change. */
    var row: suspend () -> ChatListRowFfi? = { null }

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
            "groupDetails" to { _ ->
                testGroupMutationResult(listOf(INVITER), emptyList()).details.copy(group = checkNotNull(group))
            },
            "groupMembers" to { _ -> members },
            "listMedia" to { _ -> emptyList<Any>() },
            "chatListRow" to { args -> answered(args) { row() } },
        )

    /** The ways out of a chat. */
    private val departures: Map<String, (Array<out Any?>?) -> Any?> =
        mapOf(
            "leaveGroup" to { args -> answered(args) { leave().let { settled.summary } } },
            "cancelLeave" to { args -> answered(args) { cancelLeave() } },
            "deleteGroupLocal" to { args -> answered(args) { row = { null } } },
            "declineGroupInvite" to { _ ->
                testGroupMutationResult(listOf(INVITER), emptyList()).let {
                    GroupInviteDeclineResultFfi(it.details.group, it.summary)
                }
            },
        )

    /**
     * Runs [answer] as the body of a proxied call, so it may wait or fail like the native one. A native call that does
     * not suspend blocks its caller's thread meanwhile.
     */
    private fun answered(
        arguments: Array<out Any?>?,
        answer: suspend () -> Any?,
    ): Any? {
        @Suppress("UNCHECKED_CAST")
        val caller = arguments?.lastOrNull() as? Continuation<Any?> ?: return runBlocking { answer() }
        return answer.startCoroutineUninterceptedOrReturn(caller)
    }

    companion object {
        /** A change MDK made and published. */
        private val settled = testGroupMutationResult(emptyList(), emptyList())

        /** Someone else is still in the group, so leaving it is a request to MDK and not a local deletion. */
        private val members =
            listOf(ACCOUNT, INVITER).map { AppGroupMemberRecordFfi(it, account = null, local = it == ACCOUNT) }

        /** MDK was asked to download the picture it selected for a chat or person. */
        const val STORED_PICTURE_REQUEST = "requestAvatarAssets"

        /** MDK was asked to download a group's encrypted image. */
        const val GROUP_IMAGE_REQUEST = "downloadGroupBlossomImage"

        /** The option of [ChatPicturePlace]'s poll that the inviter chose. */
        const val POLL_OPTION = "soup"
    }
}
