package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.submittedMemberLabels
import java.util.Locale

internal fun submittedNewGroupName(value: TextFieldValue): String = value.text.trim()

/** Canonical member hex used consistently across selection, draft admin state, and submission capture. */
internal fun canonicalMemberHex(ref: String): String = ref.trim().lowercase(Locale.ROOT)

/** Normalizes and deduplicates initial co-admin member hexes in deterministic order. */
internal fun canonicalInitialAdminIds(ids: Iterable<String>): Set<String> =
    buildSet {
        ids.forEach { raw ->
            val key = canonicalMemberHex(raw)
            if (key.isNotEmpty()) add(key)
        }
    }

/** Resolves the pinned account's canonical hex ID without reading a different active account. */
internal fun WhiteNoiseAppState.accountHexForRef(accountRef: String?): String? =
    accountRef?.let { ref ->
        accounts
            .firstOrNull { it.label == ref }
            ?.accountIdHex
            ?.let(::canonicalMemberHex)
            ?.takeIf(String::isNotEmpty)
    }

/** Details stay editable until creation is busy or a canonical retry pins the group. */
internal fun newGroupDetailsEditable(
    retryGroupIdHex: String?,
    busy: Boolean,
    imagePreparing: Boolean,
): Boolean = retryGroupIdHex == null && !busy && !imagePreparing

/** Freeze the normalized recipients, text and prepared image at the original submission boundary. */
internal fun captureNewGroupSubmission(
    draft: NewGroupDraft,
    members: List<RecipientSearch.Candidate>,
    image: ImageUploadDraft?,
    retentionSecs: Long,
): NewGroupSubmission {
    val recipients =
        newChatMemberRefs(
            directMessage = false,
            normalizedPendingRecipients = emptyList(),
            initialMemberRefs = members.map { it.accountIdHex },
        )
    val creatorKey = draft.activeAccountIdHex?.let(::canonicalMemberHex)
    val initialAdmins =
        recipients.filter { ref ->
            val key = canonicalMemberHex(ref)
            key.isNotEmpty() && key != creatorKey && key in draft.initialAdminIds
        }
    return NewGroupSubmission(
        name =
            draft.name.text
                .toString()
                .trim(),
        description =
            draft.description.text
                .toString()
                .trim()
                .takeIf { it.isNotEmpty() },
        members = recipients,
        image = image,
        disappearingMessageSecs = retentionSecs,
        memberLabels = submittedMemberLabels(members),
        initialAdmins = initialAdmins,
    )
}
