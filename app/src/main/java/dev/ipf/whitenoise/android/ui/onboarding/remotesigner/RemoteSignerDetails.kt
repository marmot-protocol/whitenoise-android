package dev.ipf.whitenoise.android.ui.onboarding.remotesigner

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseOutlinedButton
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.settings.FullPublicKey
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** The relay [hosts] in a connection code, and that the account is confirmed after the signer connects. */
@Suppress("FunctionNaming")
@Composable
internal fun RemoteSignerRelays(hosts: List<String>) {
    Column(Modifier.fillMaxWidth().testTag("remote_signer.relays")) {
        Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
            Text(
                stringResource(R.string.relays),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.semantics { heading() },
            )
            hosts.forEach { Text(it, style = MaterialTheme.typography.bodyMedium) }
        }
        RemoteSignerReviewSupporting(stringResource(R.string.remote_signer_relays_detail))
    }
}

/** Names the account the signer answered for, in full, before anything is saved for it. */
@Suppress("FunctionNaming")
@Composable
internal fun RemoteSignerAccountConfirmation(publicKey: String) {
    val copier = rememberClipboardCopier()
    Column(
        Modifier.fillMaxWidth().testTag("remote_signer.confirm"),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Section),
    ) {
        Text(
            stringResource(R.string.remote_signer_confirm_body),
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        FullPublicKey(
            npub = publicKey,
            modifier = Modifier.fillMaxWidth(),
            testTag = "remote_signer.confirm.key",
            label = stringResource(R.string.public_key),
            textAlign = TextAlign.Start,
        )
        WhiteNoiseOutlinedButton(
            onClick = { copier.copy(publicKey) },
            modifier = Modifier.fillMaxWidth().testTag("remote_signer.confirm.copy"),
        ) {
            Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null)
            Text(stringResource(R.string.copy_public_key), Modifier.padding(start = WhiteNoiseSpacing.Related))
        }
    }
}
