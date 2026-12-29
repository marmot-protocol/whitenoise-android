package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.MediaAutoDownloadMatrix
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.MediaAutoDownloadType

/** Customized accounts retain their previous cost limit until that switch is changed. */
@Composable
internal fun MediaAutoDownloadMatrix.downloadNetworkLabel(
    type: MediaAutoDownloadType,
    network: MediaAutoDownloadNetwork,
): String {
    if (network == MediaAutoDownloadNetwork.Metered && excludesHotspots(type)) {
        return stringResource(R.string.network_metered_excluding_wifi)
    }
    val label = stringResource(network.labelRes)
    return if (requiresUnmetered(type, network)) stringResource(R.string.download_unmetered_only, label) else label
}

/** Resolve localised strings before the non-composable settings row builder runs. */
@Composable
internal fun MediaAutoDownloadMatrix.downloadNetworkLabels() =
    MediaAutoDownloadType.entries.associateWith { type ->
        MediaAutoDownloadNetwork.entries.associateWith { downloadNetworkLabel(type, it) }
    }
