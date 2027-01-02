package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.core.RecipientSearch
import dev.ipf.whitenoise.android.core.selectionFingerprint
import org.json.JSONArray
import org.json.JSONException

/**
 * The fields a selection keeps of [person] when its screen is recreated: public references, a name to show until the
 * profile is read, its source, and whether the user looked them up to load their picture (#6279).
 * A directory selection also keeps the public names and address used for warnings,
 * and the fingerprint of the local profile seen at selection.
 */
internal fun savedRecipient(person: RecipientSearch.Candidate): List<String> {
    val name = person.displayName.takeUnless { person.displayNameIsNotificationHint }
    val identity =
        when {
            name != null && person.displayNameIsRealName -> LOOKED_UP.takeIf { person.isLookedUp }.orEmpty()
            person.isLookedUp -> LOOKED_UP_FALLBACK
            else -> FALLBACK
        }
    val flags = if (person.hasNickname) NICKNAME_PREFIX + identity else identity
    val profile = person.searchProfile
    val fingerprint = person.cachedProfileAtSelection?.selectionFingerprint() ?: person.savedSelectionProfile
    val savedFlags =
        if (profile == null) {
            flags
        } else {
            val claims = JSONArray(listOf(fingerprint, profile.name, profile.displayName, profile.nip05))
            flags + CLAIM_SEPARATOR + claims
        }
    return listOf(person.accountIdHex, name ?: person.npub, person.npub, savedFlags)
}

/** Saves the selected public names and addresses from the last profile the picker showed. */
internal fun recipientSelectionSaver(selectedProfiles: () -> Map<String, UserProfileMetadataFfi> = { emptyMap() }) =
    listSaver<SnapshotStateList<RecipientSearch.Candidate>, String>(
        save = { selected ->
            val observed = selectedProfiles()
            selected.flatMap { person -> savedRecipient(person.withObservedClaims(observed[person.accountIdHex])) }
        },
        restore = { saved -> restoredRecipients(saved).toMutableStateList() },
    )

/** Records the first local comparison or replaces captured claims with a changed profile. */
internal fun RecipientSearch.Candidate.withObservedClaims(profile: UserProfileMetadataFfi?): RecipientSearch.Candidate {
    if (profile == null) return this
    if (keepsCapturedName(profile)) {
        return if (awaitsSelectionProfile) copy(cachedProfileAtSelection = profile) else this
    }
    val name = ProfileSanitizer.displayName(profile.displayName) ?: ProfileSanitizer.displayName(profile.name)
    val fallback = if (!displayNameIsRealName) displayName else npub
    return copy(
        displayName = name ?: fallback,
        displayNameIsRealName = name != null,
        searchProfile = profile,
        cachedProfileAtSelection = profile,
        savedSelectionProfile = null,
        displayNameIsNotificationHint = false,
    )
}

/** The people [savedRecipient] kept in [saved]. An incomplete last person is dropped. */
internal fun restoredRecipients(saved: List<String>): List<RecipientSearch.Candidate> =
    saved.chunked(SAVED_RECIPIENT_FIELDS).filter { it.size == SAVED_RECIPIENT_FIELDS }.map { fields ->
        val (hex, name, npub) = fields
        val flags = fields.last().substringBefore(CLAIM_SEPARATOR)
        val claims = savedClaims(fields.last())
        val identity = flags.removePrefix(NICKNAME_PREFIX)
        RecipientSearch.Candidate(
            hex,
            name,
            npub,
            isLookedUp = identity == LOOKED_UP || identity == LOOKED_UP_FALLBACK,
            displayNameIsRealName = identity != FALLBACK && identity != LOOKED_UP_FALLBACK,
            hasNickname = flags.startsWith(NICKNAME_PREFIX),
            searchProfile =
                claims?.let {
                    UserProfileMetadataFfi(
                        name = it.stringOrNull(CLAIM_NAME_INDEX),
                        displayName = it.stringOrNull(CLAIM_DISPLAY_NAME_INDEX),
                        about = null,
                        picture = null,
                        nip05 = it.stringOrNull(CLAIM_ADDRESS_INDEX),
                        lud16 = null,
                    )
                },
            savedSelectionProfile = claims?.stringOrNull(CLAIM_PROFILE_INDEX),
        )
    }

/** Reads the optional claim fields, leaving selections from older versions intact. */
private fun savedClaims(flags: String): JSONArray? {
    val encoded = flags.substringAfter(CLAIM_SEPARATOR, "")
    if (encoded.isEmpty()) return null
    return try {
        JSONArray(encoded)
    } catch (_: JSONException) {
        null
    }
}

/** Normalizes explicit JSON nulls and absent fields to Kotlin null. */
private fun JSONArray.stringOrNull(index: Int): String? = if (isNull(index)) null else optString(index)

private const val SAVED_RECIPIENT_FIELDS = 4
private const val CLAIM_SEPARATOR = "|"
private const val CLAIM_PROFILE_INDEX = 0
private const val CLAIM_NAME_INDEX = 1
private const val CLAIM_DISPLAY_NAME_INDEX = 2
private const val CLAIM_ADDRESS_INDEX = 3

/** Flags in the last field of a saved recipient. */
private const val LOOKED_UP = "looked-up"
private const val LOOKED_UP_FALLBACK = "looked-up-fallback"
private const val FALLBACK = "fallback"
private const val NICKNAME_PREFIX = "nickname:"
