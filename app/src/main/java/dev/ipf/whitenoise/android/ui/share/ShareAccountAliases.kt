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

/**
 * Remembers display and search aliases for [accountIds], deferring identity/npub alias resolution
 * when [includeIdentity] is false so initial picker render avoids formatting keys for every chat.
 */
@Composable
internal fun rememberShareAccountAliases(
    appState: WhiteNoiseAppState,
    ownerAccountRef: String?,
    accountIds: List<String>,
    includeIdentity: Boolean = true,
): Map<String, ShareAccountAliases> =
    buildMap {
        accountIds.distinct().forEach { accountIdHex ->
            key(accountIdHex) {
                val revision = appState.profileAccountRevisionForCompose(accountIdHex)
                put(
                    accountIdHex,
                    remember(appState, ownerAccountRef, accountIdHex, revision, includeIdentity) {
                        val human = appState.pickerNames(ownerAccountRef, accountIdHex)
                        ShareAccountAliases(
                            displayName = human.firstOrNull() ?: appState.shortNpub(accountIdHex),
                            human = human,
                            identity =
                                if (includeIdentity) {
                                    listOfNotNull(
                                        accountIdHex,
                                        appState.npubForDisplay(accountIdHex).takeIf(String::isNotBlank),
                                    ).distinct()
                                } else {
                                    emptyList()
                                },
                        )
                    },
                )
            }
        }
    }
