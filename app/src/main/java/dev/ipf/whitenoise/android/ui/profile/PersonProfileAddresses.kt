package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.Nip05Address
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Published Nostr and Lightning addresses keep their original order and copy behavior. A non-contact's Nostr address
 * carries the tap that looks it up (#4803).
 */
@Suppress("FunctionNaming")
@Composable
internal fun PersonProfileAddresses(
    person: PersonProfilePresentation,
    onCopyLightning: () -> Unit,
) {
    person.nip05?.let { address ->
        Row(
            horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related / 2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                Nip05Address.forDisplay(address),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
            if (person.nip05Verified) {
                Icon(
                    painterResource(R.drawable.ic_verified_filled),
                    stringResource(R.string.profile_nip05_verified),
                    Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        person.nip05Check?.let { ProfileNip05LookupAction(it) }
    }
    person.lightningAddress?.let { address ->
        PersonProfileLightningRow(address = address, onCopy = onCopyLightning)
    }
}

/** Copies the published Lightning address using a single accessible row. */
@Suppress("FunctionNaming")
@Composable
private fun PersonProfileLightningRow(
    address: String,
    onCopy: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .heightIn(min = 48.dp)
                .clickable(
                    role = Role.Button,
                    onClickLabel = stringResource(R.string.copy),
                    onClick = onCopy,
                ).padding(horizontal = WhiteNoiseSpacing.Related)
                .testTag("person_profile.lightning"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.person_lightning_display, address),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Icon(
            painterResource(R.drawable.ic_content_copy),
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
