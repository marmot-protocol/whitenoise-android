package dev.ipf.whitenoise.android.ui.chats.newchat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import dev.ipf.marmotkit.UserDirectorySearchResultFfi
import dev.ipf.marmotkit.UserSearchSubscription
import dev.ipf.marmotkit.UserSearchUpdateFfi
import dev.ipf.whitenoise.android.core.Nip05Resolver
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.marmotIoOwned

/**
 * Every search a recipient field can make. [searchDevice] never leaves the device, so typing may call it.
 * [openDirectory] and [resolveAddress] send the query to someone else and run only after an explicit tap.
 */
internal interface RecipientSearchSource {
    /** Public profiles MDK already holds for any connected account. */
    suspend fun searchDevice(
        accountIdHex: String,
        query: String,
    ): List<UserDirectorySearchResultFfi>

    /** Sends [query] to the public directory MDK is configured with and streams its results. */
    suspend fun openDirectory(
        accountIdHex: String,
        query: String,
    ): RecipientDirectoryStream

    /** Asks the domain of a complete NIP-05 [address] for its public key. */
    suspend fun resolveAddress(address: String): String?
}

/** One open directory search. Closing it cancels the native work. */
internal interface RecipientDirectoryStream : AutoCloseable {
    /** Waits for the next batch of results, or returns null once the search has ended. */
    suspend fun nextUpdate(): UserSearchUpdateFfi?
}

/** Lets a test record which searches a real screen makes. Production leaves it unset. */
internal val LocalRecipientSearchSource = staticCompositionLocalOf<RecipientSearchSource?> { null }

/** The search source for [appState]'s native runtime. */
@Composable
internal fun rememberRecipientSearchSource(appState: WhiteNoiseAppState): RecipientSearchSource {
    val override = LocalRecipientSearchSource.current
    return remember(appState, override) { override ?: MarmotRecipientSearchSource(appState) }
}

private class MarmotRecipientSearchSource(
    private val appState: WhiteNoiseAppState,
) : RecipientSearchSource {
    /** Reads MDK's cached profiles without opening a network search. */
    override suspend fun searchDevice(
        accountIdHex: String,
        query: String,
    ): List<UserDirectorySearchResultFfi> {
        val limit = DEVICE_SEARCH_LIMIT
        return appState.marmotIo { searchCachedUsers(accountIdHex, query, limit) }
    }

    /** Starts the native search; the caller closes the returned stream. */
    @Suppress("MissingUseCall") // The returned stream owns the subscription and closes it.
    override suspend fun openDirectory(
        accountIdHex: String,
        query: String,
    ): RecipientDirectoryStream {
        // A cancellation as marmotIo returns would otherwise drop the opened search unclosed (#3718).
        val subscription =
            appState.marmotIoOwned(UserSearchSubscription::close) {
                searchUsers(
                    accountIdHex = accountIdHex,
                    query = query,
                    radiusStart = USER_SEARCH_RADIUS_START,
                    radiusEnd = USER_SEARCH_RADIUS_END,
                )
            }
        return object : RecipientDirectoryStream {
            /** Reads the native subscription off the main thread. */
            override suspend fun nextUpdate() = appState.marmotIo { subscription.nextUpdate() }

            /** Cancels the native search. */
            override fun close() = subscription.close()
        }
    }

    /** Contacts only the domain named in [address]. */
    override suspend fun resolveAddress(address: String): String? = Nip05Resolver.resolve(address)
}

internal const val DEVICE_SEARCH_LIMIT: UInt = 100u
private const val USER_SEARCH_RADIUS_START: UByte = 1u
private const val USER_SEARCH_RADIUS_END: UByte = 2u
