package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.Nip05Resolver
import dev.ipf.whitenoise.android.ui.chats.newchat.recipientNip05Verified

/** What the profile shows beside a published NIP-05 address (#4803). */
internal enum class ProfileNip05Status {
    /** Nothing extra: no address, an unknown relationship, a contact still being checked, or a failed contact check. */
    Quiet,

    /** A non-contact's address that has not been looked up; a tap may contact its domain. */
    Offered,

    /** A tapped lookup is in flight. */
    Checking,

    /** The domain names this person's key for the address. */
    Verified,

    /** A tapped lookup did not confirm the address. */
    NotVerified,
}

/**
 * Decides what a profile shows for [address], contacting its domain only for a contact or after a tap. A matching
 * result already in memory is shown for anyone without a request. [contact] is null while the relationship is
 * unknown, which never counts as a contact.
 */
internal suspend fun profileNip05Status(
    address: String,
    targetHex: String,
    contact: Boolean?,
    tapped: Boolean,
    peekCached: (String) -> String?,
    resolve: suspend (String) -> String?,
): ProfileNip05Status {
    if (recipientNip05Verified(address, peekCached(address), targetHex)) return ProfileNip05Status.Verified
    if (!tapped && contact != true) {
        return if (contact == null) ProfileNip05Status.Quiet else ProfileNip05Status.Offered
    }
    val verified = recipientNip05Verified(address, resolve(address), targetHex)
    return when {
        verified -> ProfileNip05Status.Verified
        tapped -> ProfileNip05Status.NotVerified
        else -> ProfileNip05Status.Quiet
    }
}

/**
 * The NIP-05 check for one opened profile. A tap is counted here, so permission to contact the domain is forgotten
 * together with the address and person it was given for.
 */
@Stable
internal class ProfileNip05Check(
    val address: String?,
) {
    /** The domain a tap would contact, named on the action so the person knows who learns of the lookup. */
    val domain: String? = address?.substringAfterLast('@')?.takeIf { it.isNotBlank() }

    var status by mutableStateOf(ProfileNip05Status.Quiet)
        internal set

    /** How many times the person asked to contact the domain. Zero means only a contact may be checked. */
    var requests by mutableIntStateOf(0)
        private set

    /** Asks for one lookup of this address. A tap while one runs asks for nothing more. */
    fun lookUp() {
        if (address == null || status == ProfileNip05Status.Checking) return
        status = ProfileNip05Status.Checking
        requests++
    }
}

/**
 * Checks a contact's address on open and anyone else's only after [ProfileNip05Check.lookUp]. Once the person has
 * tapped, a later change of relationship does not start another request.
 */
@Composable
internal fun rememberProfileNip05Check(
    address: String?,
    targetHex: String?,
    contact: Boolean?,
    peekCached: (String) -> String? = Nip05Resolver::peekCached,
    resolve: suspend (String) -> String? = { Nip05Resolver.resolve(it) },
): ProfileNip05Check {
    val check = remember(address, targetHex) { ProfileNip05Check(address?.takeIf { targetHex != null }) }
    val untappedContact = contact.takeIf { check.requests == 0 }
    LaunchedEffect(check, check.requests, untappedContact) {
        val checked = check.address ?: return@LaunchedEffect
        val target = targetHex ?: return@LaunchedEffect
        // A contact is checked quietly, so an offer shown while the follow list loaded is withdrawn first.
        if (check.requests == 0 && contact == true) check.status = ProfileNip05Status.Quiet
        check.status = profileNip05Status(checked, target, contact, check.requests > 0, peekCached, resolve)
    }
    return check
}

/**
 * The action under a non-contact's address: a text button naming the domain it contacts, progress while the lookup
 * runs, and a short message when the address could not be verified.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ProfileNip05LookupAction(check: ProfileNip05Check) {
    val domain = check.domain ?: return
    val status = check.status
    if (status != ProfileNip05Status.Offered &&
        status != ProfileNip05Status.Checking &&
        status != ProfileNip05Status.NotVerified
    ) {
        return
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        if (status == ProfileNip05Status.NotVerified) {
            Text(
                stringResource(R.string.user_search_address_unverified),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content),
                textAlign = TextAlign.Center,
            )
        }
        val checking = status == ProfileNip05Status.Checking
        val inProgress = stringResource(R.string.button_in_progress)
        TextButton(
            onClick = check::lookUp,
            enabled = !checking,
            modifier =
                Modifier.testTag(PROFILE_NIP05_LOOKUP_TAG).semantics {
                    if (checking) stateDescription = inProgress
                },
            // Busy keeps the label at full contrast, so the named action stays readable while it cannot be tapped.
            colors = ButtonDefaults.textButtonColors(disabledContentColor = MaterialTheme.colorScheme.primary),
            contentPadding = ButtonDefaults.TextButtonWithIconContentPadding,
        ) {
            if (checking) {
                CircularProgressIndicator(
                    Modifier.size(ButtonDefaults.IconSize).clearAndSetSemantics { },
                    color = LocalContentColor.current,
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            }
            Text(
                stringResource(R.string.user_search_address_action, domain),
                style = LocalTextStyle.current.copy(textDirection = TextDirection.Content),
                textAlign = TextAlign.Center,
            )
        }
    }
}

internal const val PROFILE_NIP05_LOOKUP_TAG = "person_profile.nip05_lookup"
