package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.audio.preferredDomainWords
import dev.ipf.whitenoise.android.core.ProfileSanitizer

/**
 * What a speech request for one chat may hint at, most useful first: member names, the group's own title, then
 * White Noise's vocabulary.
 *
 * Everything dynamic is read from memory when the sequence is consumed, so it can only name people in
 * [groupIdHex] of [accountRef] and never starts a profile, database or relay read. Private nicknames stay in the
 * app: only names the members published themselves are offered. Call it from the main thread.
 */
internal fun WhiteNoiseAppState.preferredSpeechWordCandidates(
    accountRef: String,
    groupIdHex: String,
): Sequence<String> =
    sequence {
        val mounted = conversationControllers.newestMatching(accountRef, groupIdHex)
        val listed = boundChats(accountRef)?.chatItemForGroup(groupIdHex)
        // A chat that is still opening has no roster of its own yet, but its list row may.
        val members = mounted?.members?.ifEmpty { null } ?: listed?.memberSnapshot?.members.orEmpty()
        members.forEach { member -> profiles.peekChatMemberNameOrNull(member.memberIdHex)?.let { yield(it) } }
        // An unnamed chat's title only repeats a member name or a headcount.
        ProfileSanitizer.displayName(mounted?.group?.name ?: listed?.group?.name)?.let { yield(it) }
        yieldAll(preferredDomainWords)
    }
