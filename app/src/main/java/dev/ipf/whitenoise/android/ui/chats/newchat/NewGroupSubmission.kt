package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.CreateGroupOptionsFfi
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.state.SubmittedMemberLabel

private typealias CreateGroupWithOptions = suspend (String, List<String>, CreateGroupOptionsFfi) -> String

private typealias CreateGroupWithPreparedImage = suspend (String, List<String>, String?, String) -> String

/** Immutable values captured before external callbacks or native suspension can change the editing UI. */
internal data class NewGroupSubmission(
    val name: String,
    val description: String?,
    val members: List<String>,
    val image: ImageUploadDraft?,
    val disappearingMessageSecs: Long = 0L,
    val memberLabels: Map<String, SubmittedMemberLabel> = emptyMap(),
    val initialAdmins: List<String> = emptyList(),
    val preparedImageUploadId: String? = null,
) {
    /** Deduplicated, byte-identical subset of [members] requested as founding co-admins. */
    internal fun resolvedInitialAdmins(): List<String> {
        if (initialAdmins.isEmpty() || members.isEmpty()) return emptyList()
        val requested = initialAdmins.mapTo(HashSet(initialAdmins.size)) { canonicalMemberHex(it) }
        val seen = HashSet<String>(requested.size)
        return members.mapNotNull { member ->
            val key = canonicalMemberHex(member)
            member.takeIf { key.isNotEmpty() && key in requested && seen.add(key) }
        }
    }

    /** Returns the durable prepared upload ID only when `createGroupWithPreparedInitialImage` supports every option. */
    internal fun eligiblePreparedImageUploadId(): String? =
        preparedImageUploadId?.takeIf { uploadId ->
            uploadId.isNotBlank() &&
                image != null &&
                disappearingMessageSecs == 0L &&
                resolvedInitialAdmins().isEmpty() &&
                image.initialGroupImage().sourceUrl == null
        }

    /** Routes to MDK's prepared-image fast path when eligible, otherwise falls back to founding options. */
    suspend fun createWith(
        createWithPreparedImage: CreateGroupWithPreparedImage,
        createWithOptions: CreateGroupWithOptions,
    ): String {
        val uploadId = eligiblePreparedImageUploadId()
        return if (uploadId != null) {
            createWithPreparedImage(name, members, description, uploadId)
        } else {
            createWith(createWithOptions)
        }
    }

    /** Maps one immutable submission into MDK's atomic founding-options boundary. */
    suspend fun createWith(create: CreateGroupWithOptions): String =
        create(
            name,
            members,
            CreateGroupOptionsFfi(
                description = description,
                initialImage = image?.initialGroupImage(),
                disappearingMessageSecs = disappearingMessageSecs.toULong(),
                initialAdmins = resolvedInitialAdmins(),
            ),
        )
}
