package dev.ipf.whitenoise.android.state

import java.util.Locale

/**
 * The group member context a profile sheet was opened from (#4892): the account that owns the
 * group, the group itself and the member whose local history the sheet may read. A profile opened
 * from anywhere else carries no context.
 */
internal data class ProfileGroupContext(
    val accountRef: String,
    val groupIdHex: String,
    val memberIdHex: String,
)

/**
 * [accountRef], [groupIdHex] and [memberIdHex] as a profile context, or null when any of them is
 * missing. Group and member ids are folded to the lowercase hex MDK stores, so a lookup built from
 * this context matches a record regardless of the caller's spelling. The account reference is an
 * opaque label and keeps exactly the spelling its owner supplied.
 */
internal fun profileGroupContext(
    accountRef: String?,
    groupIdHex: String?,
    memberIdHex: String?,
): ProfileGroupContext? {
    val account = accountRef?.takeIf { it.isNotBlank() }
    val group = groupIdHex?.canonicalId()
    val member = memberIdHex?.canonicalId()
    return if (account != null && group != null && member != null) {
        ProfileGroupContext(accountRef = account, groupIdHex = group, memberIdHex = member)
    } else {
        null
    }
}

/**
 * This conversation's context for a profile opened from [memberIdHex]'s member row, message avatar
 * or sender name, or null in a direct message where there is no group membership to describe.
 */
internal fun ConversationController.profileGroupContextFor(memberIdHex: String): ProfileGroupContext? =
    if (isDm) null else profileGroupContext(boundAccountRef, group.groupIdHex, memberIdHex)

/** Trims and lowercases a nonblank group or member ID before a context comparison. */
private fun String.canonicalId(): String? = trim().lowercase(Locale.ROOT).takeIf { it.isNotEmpty() }
