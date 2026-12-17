package dev.ipf.whitenoise.android.ui.share

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.pickerNames

internal data class ShareAccountAliases(
    val displayName: String,
    val human: List<String>,
    val identity: List<String>,
)

@Composable
internal fun rememberShareAccountAliases(
    appState: WhiteNoiseAppState,
    ownerAccountRef: String?,
    accountIds: List<String>,
): Map<String, ShareAccountAliases> =
    buildMap {
        accountIds.distinct().forEach { accountIdHex ->
            key(accountIdHex) {
                val revision = appState.profileAccountRevisionForCompose(accountIdHex)
                put(
                    accountIdHex,
                    remember(appState, ownerAccountRef, accountIdHex, revision) {
                        val human = appState.pickerNames(ownerAccountRef, accountIdHex)
                        ShareAccountAliases(
                            displayName = human.firstOrNull() ?: appState.shortNpub(accountIdHex),
                            human = human,
                            identity =
                                listOfNotNull(
                                    accountIdHex,
                                    appState.npubForDisplay(accountIdHex).takeIf(String::isNotBlank),
                                ).distinct(),
                        )
                    },
                )
            }
        }
    }
