package dev.ipf.whitenoise.android.ui.chats.newchat

import dev.ipf.marmotkit.MatchQualityFfi
import dev.ipf.marmotkit.MatchedFieldFfi
import dev.ipf.marmotkit.SearchUpdateTriggerFfi
import dev.ipf.marmotkit.UserDirectorySearchResultFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.marmotkit.UserSearchUpdateFfi
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.CopyOnWriteArrayList

/** Records every search a recipient screen makes. The directory and address stay pending until a test answers. */
internal class RecordingRecipientSearchSource(
    private val device: suspend (String) -> List<UserDirectorySearchResultFfi> = { emptyList() },
) : RecipientSearchSource {
    val deviceQueries = CopyOnWriteArrayList<String>()
    val directoryQueries = CopyOnWriteArrayList<String>()
    val addressLookups = CopyOnWriteArrayList<String>()
    val directoryStreams = CopyOnWriteArrayList<RecordingDirectoryStream>()
    val addressExits = CopyOnWriteArrayList<String>()
    val addressAnswers = Channel<String?>(Channel.UNLIMITED)

    /** Everything that would have left the device, in either direction. */
    val external: List<String> get() = directoryQueries + addressLookups

    /** Records an on-device search and answers it from [device]. */
    override suspend fun searchDevice(
        accountIdHex: String,
        query: String,
    ): List<UserDirectorySearchResultFfi> {
        deviceQueries += query
        return device(query)
    }

    /** Records a query sent to the directory and hands the test its stream. */
    override suspend fun openDirectory(
        accountIdHex: String,
        query: String,
    ): RecipientDirectoryStream {
        directoryQueries += query
        return RecordingDirectoryStream().also { directoryStreams += it }
    }

    /** Records an address sent to its domain and waits for the test to answer. */
    override suspend fun resolveAddress(address: String): String? {
        addressLookups += address
        return try {
            addressAnswers.receive()
        } finally {
            addressExits += address
        }
    }
}

/** One recorded directory search whose results, end and failure a test decides. */
internal class RecordingDirectoryStream : RecipientDirectoryStream {
    private val updates = Channel<Result<UserSearchUpdateFfi>>(Channel.UNLIMITED)

    @Volatile
    var closed = false
        private set

    /** Delivers [results] and leaves the search running. */
    fun find(vararg results: UserDirectorySearchResultFfi) {
        updates.trySend(Result.success(searchUpdate(SearchUpdateTriggerFfi.CachedResultsFound, results.toList())))
    }

    /** Delivers [results] and ends the search. */
    fun complete(vararg results: UserDirectorySearchResultFfi) {
        find(*results)
        updates.trySend(Result.success(searchUpdate(SearchUpdateTriggerFfi.SearchCompleted)))
    }

    /** Makes the search fail as it would offline. */
    fun fail() {
        updates.trySend(Result.failure(IllegalStateException("offline")))
    }

    /** Waits for the update or failure the test sends next. */
    override suspend fun nextUpdate(): UserSearchUpdateFfi? = updates.receive().getOrThrow()

    /** Records that the picker cancelled the search. */
    override fun close() {
        closed = true
    }
}

/** A public profile as MDK returns it from either search. */
internal fun searchRow(
    hex: String,
    name: String,
    followed: Boolean = false,
) = UserDirectorySearchResultFfi(
    accountIdHex = hex,
    npub = "npub1$hex",
    radius = 2u,
    isFollowedBySearcher = followed,
    matchedField = MatchedFieldFfi.DISPLAY_NAME,
    matchQuality = MatchQualityFfi.PREFIX,
    providerRank = null,
    profile = UserProfileMetadataFfi(null, name, null, null, null, null, null),
)

/** One native update that adds [new] results. */
private fun searchUpdate(
    trigger: SearchUpdateTriggerFfi,
    new: List<UserDirectorySearchResultFfi> = emptyList(),
) = UserSearchUpdateFfi(trigger, new, emptyList(), new.size.toUInt())

/** Lookup actions for a render-only fixture; pass callbacks to record taps. */
internal fun recipientLookupActions(
    searchDirectory: () -> Unit = {},
    lookUpAddress: () -> Unit = {},
    cancel: (RecipientLookupProgress) -> Unit = {},
    retryDevice: () -> Unit = {},
) = RecipientLookupActions(searchDirectory, lookUpAddress, cancel, retryDevice)
