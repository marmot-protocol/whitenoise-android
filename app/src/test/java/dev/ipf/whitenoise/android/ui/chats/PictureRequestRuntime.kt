package dev.ipf.whitenoise.android.ui.chats

import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AvatarBytesFfi
import dev.ipf.marmotkit.GroupInviteDeclineResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PollVoteFfi
import dev.ipf.marmotkit.PollVotePageFfi
import dev.ipf.marmotkit.TimelineUserReactionFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.testGroupMutationResult
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList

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

    val runtime = AppMarmotRuntime("picture-requests", native())

    /** Answers one native call. */
    private fun native(): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "requestAvatarAssets" -> requests.add(STORED_PICTURE_REQUEST).let { }
                "downloadGroupBlossomImage" -> {
                    requests += GROUP_IMAGE_REQUEST
                    throw IllegalStateException("the group image host is not reachable")
                }
                "readAvatarAssets" -> emptyList<AvatarBytesFfi>()
                "pollVotes" -> PollVotePageFfi(listOf(PollVoteFfi(INVITER, listOf(POLL_OPTION), 1uL)), false)
                "messageReactions" -> {
                    val message = checkNotNull(args)[2] as String
                    listOf(TimelineUserReactionFfi("66".repeat(32), message, INVITER, "👍", 1uL))
                }
                "groupDetails" ->
                    testGroupMutationResult(listOf(INVITER), emptyList()).details.copy(group = checkNotNull(group))
                "declineGroupInvite" ->
                    testGroupMutationResult(listOf(INVITER), emptyList()).let {
                        GroupInviteDeclineResultFfi(it.details.group, it.summary)
                    }
                "toString" -> "PictureRequestRuntime"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> throw IllegalArgumentException("Marmot is not initialized")
            }
        } as MarmotInterface

    companion object {
        /** MDK was asked to download the picture it selected for a chat or person. */
        const val STORED_PICTURE_REQUEST = "requestAvatarAssets"

        /** MDK was asked to download a group's encrypted image. */
        const val GROUP_IMAGE_REQUEST = "downloadGroupBlossomImage"

        /** The option of [ChatPicturePlace]'s poll that the inviter chose. */
        const val POLL_OPTION = "soup"
    }
}
