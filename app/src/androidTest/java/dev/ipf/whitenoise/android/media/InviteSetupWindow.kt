package dev.ipf.whitenoise.android.media

import dev.ipf.marmotkit.Marmot
import dev.ipf.whitenoise.android.state.requireCreatedGroupId

/**
 * Creates a generated group, waits for [joiner] to accept its welcome and returns the group id.
 *
 * Since mdk#4686 a group tree over 64 KiB travels through the blob server, so creating and joining a group can
 * upload and download an invite blob. The two control requests bracket that setup in the fixture ledger, and the
 * host leaves the invite blob out of the exact attachment counts every scenario checks.
 */
internal suspend fun createJoinedFixtureGroup(
    marmot: Marmot,
    blobPort: Int,
    creator: String,
    name: String,
    members: List<String>,
    joiner: String,
): String {
    HeldAttachmentCancellationProbe.control(blobPort, "/__invite-setup-start")
    val group = marmot.createGroup(creator, name, members, null).requireCreatedGroupId()
    ControlledAttachmentProbe.awaitReceivedGroup(marmot, joiner, group)
    HeldAttachmentCancellationProbe.control(blobPort, "/__invite-setup-end")
    return group
}
