package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.EmojiSetFfi
import dev.ipf.marmotkit.EmojiSetInstallControlFfi
import dev.ipf.marmotkit.EmojiSetInstallProgressFfi
import dev.ipf.marmotkit.EmojiSetInstallResultFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.UserEmojiListFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Reads and mutates sets for the account and runtime that opened the screen. */
internal interface EmojiSetsBackend {
    /** Installed sets plus discovered ones matching [search], from MDK's local projection only. */
    suspend fun sets(search: String?): List<EmojiSetFfi>

    /** Syncs set metadata from the discovery relays; false when some relays could not be reached. */
    suspend fun discover(search: String?): Boolean

    /** Fetches the metadata of one pasted or shared address without touching image hosts. */
    suspend fun fetch(input: String): EmojiSetFfi

    /** The locally known version of [coordinate], or null once it is gone. */
    suspend fun current(coordinate: String): EmojiSetFfi?

    /** Downloads the cover through MDK's hardened fetch, after the user asked to load this set's images. */
    suspend fun cover(set: EmojiSetFfi): ByteArray

    /** Downloads one emoji of the shown version, after the user asked to load this set's images. */
    suspend fun emojiImage(
        set: EmojiSetFfi,
        shortcode: String,
    ): ByteArray

    /** Reads one emoji of the installed snapshot from local storage, without contacting its image host. */
    suspend fun installedEmojiImage(
        set: EmojiSetFfi,
        shortcode: String,
    ): ByteArray

    /** A fresh install control. The caller closes it. */
    fun newInstall(): EmojiSetInstall

    /** Reads the account's own emoji list and the sets it points to from relays. Text only; never edits the list. */
    suspend fun userList(): UserEmojiListFfi

    /** Uninstalls [coordinate] from the account's library. */
    suspend fun remove(coordinate: String)
}

/** One version-bound install and its live cancellation handle. */
internal interface EmojiSetInstall : AutoCloseable {
    /** Installs exactly this version, failing with `EmojiSetChanged` if MDK holds a newer one. */
    suspend fun run(set: EmojiSetFfi): EmojiSetInstallResultFfi

    /** MDK's latest progress snapshot for this install. */
    fun progress(): EmojiSetInstallProgressFfi

    /** Asks MDK to stop. [run] then fails with `EmojiSetInstallCancelled` and leaves the library unchanged. */
    fun cancel()
}

/** Keeps all native set operations off the UI dispatcher and tied to a captured owner. */
internal fun WhiteNoiseAppState.emojiSetsBackend(
    account: String,
    generation: Int,
    activeOwner: String?,
): EmojiSetsBackend {
    /** Runs short local [block] on `marmotIo`, cancelling when runtime, active owner, or target account changed. */
    suspend fun <T> scoped(block: suspend dev.ipf.marmotkit.MarmotInterface.() -> T): T =
        marmotIo {
            val targetExists = account == activeOwner || accounts.any { it.label == account }
            if (runtimeGeneration != generation || activeAccountRef != activeOwner || !targetExists) {
                throw CancellationException("emoji set owner changed")
            }
            block()
        }

    /** Runs remote transfer [block] on `marmotTransfer`, cancelling when owner or runtime changed. */
    suspend fun <T> scopedTransfer(block: suspend dev.ipf.marmotkit.MarmotInterface.() -> T): T =
        marmotTransfer {
            val targetExists = account == activeOwner || accounts.any { it.label == account }
            if (runtimeGeneration != generation || activeAccountRef != activeOwner || !targetExists) {
                throw CancellationException("emoji set owner changed")
            }
            block()
        }

    return object : EmojiSetsBackend {
        override suspend fun sets(search: String?): List<EmojiSetFfi> =
            scoped {
                // Discovery is capped and ordered by date. Installed sets are listed first and match the same search.
                val installed = emojiSets(account, true, search, null)
                val discovered = emojiSets(account, false, search, null)
                (installed + discovered).distinctBy { it.coordinate }
            }

        /** Refreshes discoverable emoji sets from relays on the transfer lane. */
        @Suppress("MaxLineLength")
        override suspend fun discover(search: String?): Boolean = scopedTransfer { syncEmojiSets(account, search).complete }

        /** Fetches one emoji set definition from relays on the transfer lane. */
        override suspend fun fetch(input: String): EmojiSetFfi = scopedTransfer { fetchEmojiSet(account, input) }

        override suspend fun current(coordinate: String): EmojiSetFfi? = scoped { emojiSet(account, coordinate) }

        /** Downloads the remote cover image for [set] on the transfer lane. */
        override suspend fun cover(set: EmojiSetFfi): ByteArray =
            scopedTransfer {
                fetchEmojiSetCover(account, set.coordinate, set.eventIdHex).bytes
            }

        /** Downloads one remote emoji asset image for [set] on the transfer lane. */
        override suspend fun emojiImage(
            set: EmojiSetFfi,
            shortcode: String,
        ): ByteArray = scopedTransfer { fetchEmojiSetAsset(account, set.coordinate, set.eventIdHex, shortcode).bytes }

        override suspend fun installedEmojiImage(
            set: EmojiSetFfi,
            shortcode: String,
        ): ByteArray = scoped { readInstalledCustomEmoji(account, set.coordinate, shortcode).bytes }

        /** Creates a cancellable install handle whose remote downloads execute on the transfer lane. */
        override fun newInstall(): EmojiSetInstall =
            NativeEmojiSetInstall { set, control ->
                scopedTransfer { installEmojiSet(account, set.coordinate, set.eventIdHex, control) }
            }

        /** Reads the account's emoji list on the transfer lane: MDK fetches it and its sets from relays. */
        override suspend fun userList(): UserEmojiListFfi = scopedTransfer { userEmojiList(account) }

        override suspend fun remove(coordinate: String) {
            scoped { uninstallEmojiSet(account, coordinate) }
        }
    }
}

/** One native install control, whose downloads [install] runs on the transfer lane. */
private class NativeEmojiSetInstall(
    private val install: suspend (EmojiSetFfi, EmojiSetInstallControlFfi) -> EmojiSetInstallResultFfi,
) : EmojiSetInstall {
    private val control = EmojiSetInstallControlFfi()

    /** Downloads and installs exactly this version of [set]. */
    override suspend fun run(set: EmojiSetFfi): EmojiSetInstallResultFfi = install(set, control)

    override fun progress(): EmojiSetInstallProgressFfi = control.progress()

    override fun cancel() = control.cancel()

    override fun close() = control.close()
}

/** The typed outcome of the last operation the screen reports. */
internal enum class EmojiSetNotice { Error, NotFound, Changed, Cancelled, DiscoveryIncomplete }

/** Everything the browser and preview render. Only MDK's projection, never a copy of set contents. */
internal data class EmojiSetsState(
    val sets: List<EmojiSetFfi> = emptyList(),
    val preview: EmojiSetFfi? = null,
    val busy: Boolean = false,
    /** The opening relay sync. Rows stay usable; Find, Refresh and the update check wait for it. */
    val discovering: Boolean = false,
    val progress: EmojiSetInstallProgressFfi? = null,
    val cancelling: Boolean = false,
    val notice: EmojiSetNotice? = null,
    val installedWithSkips: Int? = null,
    /** True while [sets] holds the results of a search rather than the full library. */
    val searched: Boolean = false,
    /** The account's own emoji list, read only for the browser opened from Settings or the composer. */
    val suggestions: EmojiSetSuggestions = EmojiSetSuggestions(),
)

/**
 * Owns presentation for one screen. Installed state and the version check remain in MarmotKit. [personalList] lets
 * the unfiltered browser suggest the sets from the account's own emoji list.
 */
@Suppress("TooManyFunctions") // The browser, preview and install share one screen owner.
internal class EmojiSetsController(
    private val backend: EmojiSetsBackend,
    private val personalList: Boolean = false,
    private val libraryChanged: () -> Unit,
) {
    var state by mutableStateOf(EmojiSetsState())
        private set
    private var activeInstall: EmojiSetInstall? = null
    private var closed = false
    private var search: String? = null
    private var reads = 0
    private var appliedRead = 0
    private var suggestionReads = 0
    private var pendingSuggestionLoad = false

    /** The opening sync's notice, held while a preview or an operation covers the list. */
    private var heldSyncNotice: EmojiSetNotice? = null

    /** Loads the existing projection without contacting relays or image hosts. */
    suspend fun load() = operate { refresh() }

    /**
     * Contacts only the account's discovery relays, then rereads the local projection. Waits out the opening sync.
     * The unfiltered listing then rereads the emoji list too, after discovery, which prunes sets outside its window.
     */
    suspend fun discover(search: String) {
        if (state.discovering) return
        val query = search.trim().ifBlank { null }
        var succeeded = false
        operate {
            pendingSuggestionLoad = false
            invalidateSuggestions()
            heldSyncNotice = null
            val complete = backend.discover(query)
            this.search = query
            refresh()
            if (!complete) state = state.copy(notice = EmojiSetNotice.DiscoveryIncomplete)
            succeeded = true
        }
        if (succeeded && query == null) loadSuggestions()
    }

    /**
     * Reads the account's emoji list for the browser's suggestions. Run it after any discovery: discovery prunes
     * stored sets outside its window, while this read keeps the ones the list points to. Each read replaces the
     * last; a failure clears the rows behind a Retry notice, and a read retired by [close] never lands.
     */
    suspend fun loadSuggestions(deferIfBusy: Boolean = false) {
        val eligible = personalList && !closed && !state.searched
        if (!eligible) {
            pendingSuggestionLoad = false
            return
        }
        if (state.busy) {
            if (deferIfBusy) pendingSuggestionLoad = true
            return
        }
        if (!canLoadSuggestionsNow()) return
        pendingSuggestionLoad = false
        val read = ++suggestionReads
        state = state.copy(suggestions = state.suggestions.copy(loading = true, notice = null))
        val next = readSuggestions(read)
        if (!closed && read == suggestionReads) {
            state = state.copy(suggestions = next.copy(installing = state.suggestions.installing))
        }
    }

    /** True when no discovery or suggestion read is already running. */
    private fun canLoadSuggestionsNow(): Boolean = !state.discovering && !state.suggestions.loading

    /** Runs the native emoji-list read and clears loading if cancelled before settling. */
    @Suppress("TooGenericExceptionCaught") // Any failure leaves only the retryable notice.
    private suspend fun readSuggestions(read: Int): EmojiSetSuggestions {
        var settled = false
        return try {
            backend.userList().toSuggestions().also { settled = true }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            settled = true
            EmojiSetSuggestions(notice = EmojiSetSuggestionNotice.Error)
        } finally {
            if (!settled && read == suggestionReads) {
                state = state.copy(suggestions = state.suggestions.copy(loading = false))
            }
        }
    }

    /** Retires a list read before discovery or a row decision changes the metadata it could overwrite. */
    private fun invalidateSuggestions() {
        suggestionReads++
        state = state.copy(suggestions = state.suggestions.copy(loading = false))
    }

    /**
     * Syncs the unfiltered listing without locking the rows, then rereads the projection. True when every relay
     * answered. Starting it clears the opening read's notice. Its own notice waits until no preview or operation
     * covers the list and never replaces a notice already shown there.
     */
    @Suppress("TooGenericExceptionCaught") // Failure only leaves the local projection, which Refresh retries.
    suspend fun discoverInBackground(): Boolean {
        if (closed || state.busy || state.discovering) return false
        invalidateSuggestions()
        heldSyncNotice = null
        state = state.copy(discovering = true, notice = null)
        var notice: EmojiSetNotice? = null
        return try {
            val complete = backend.discover(null)
            refresh()
            if (!complete) notice = EmojiSetNotice.DiscoveryIncomplete
            complete
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            notice = EmojiSetNotice.Error
            false
        } finally {
            state = state.copy(discovering = false)
            heldSyncNotice = notice
            releaseHeldSyncNotice()
        }
    }

    /** Opens metadata for an explicit pasted address. Images require their own action. */
    suspend fun open(input: String) =
        operate {
            show(backend.fetch(input))
            refresh()
        }

    /**
     * Rereads the local projection filtered by [search] without contacting relays, so a browser that comes back from
     * a set's page finds the results it last searched for again.
     */
    suspend fun restoreSearch(search: String) =
        operate {
            this.search = search.trim().ifBlank { null }
            refresh()
        }

    /**
     * Opens the set at [coordinate] for its own page: the version in the local projection or stored metadata when
     * available, else the one fetched from relays as [open] does for a pasted address.
     */
    suspend fun preview(coordinate: String) =
        operate {
            refresh()
            val local = state.sets.firstOrNull { it.coordinate == coordinate } ?: backend.current(coordinate)
            if (local != null) {
                show(local)
            } else {
                show(backend.fetch(coordinate))
                refresh()
            }
        }

    /** Opens a version from the current projection. */
    fun show(set: EmojiSetFfi) {
        state = state.copy(preview = set, notice = null, installedWithSkips = null)
    }

    /** Leaves the set preview without discarding the list. */
    fun dismissPreview() {
        if (state.busy) return
        state = state.copy(preview = null, notice = null, installedWithSkips = null)
        releaseHeldSyncNotice()
    }

    /** Refreshes the native projection, installs a new version and updates the composer on completion. */
    suspend fun install() {
        val set = state.preview ?: return
        installVersion(set, suggested = false)
    }

    /**
     * Installs a suggested set from its row without opening its preview. The browser stays in place with its rows
     * locked until the install ends, and a changed version waits for another tap.
     */
    suspend fun installSuggestion(set: EmojiSetFfi) {
        if (state.preview != null || state.searched) return
        installVersion(set, suggested = true)
    }

    /** The version check and install shared by the preview and a [suggested] row. */
    private suspend fun installVersion(
        set: EmojiSetFfi,
        suggested: Boolean,
    ) = operate(set, suggested) {
        if (suggested) invalidateSuggestions()
        val current = backend.current(set.coordinate)
        if (closed) return@operate
        if (suggested && current?.installed != null) refresh()
        if (current == null || current.eventIdHex != set.eventIdHex) {
            showVersion(set.coordinate, current, suggested)
            state = state.copy(notice = if (current == null) EmojiSetNotice.NotFound else EmojiSetNotice.Changed)
            return@operate
        }
        if (!suggested) state = state.copy(preview = current)
        val installed = current.installed
        if (installed != null &&
            (installed.eventIdHex == current.eventIdHex || !installed.updateAvailable)
        ) {
            return@operate
        }
        val result = installWithProgress(current, row = set.coordinate.takeIf { suggested })
        libraryChanged()
        if (!suggested) show(result.set)
        state = state.copy(installedWithSkips = result.skipped.size.takeIf { it > 0 })
        refresh()
    }

    /** Puts [current] where the user decides about [coordinate]: the preview or its suggestion row. Null drops it. */
    private fun showVersion(
        coordinate: String,
        current: EmojiSetFfi?,
        suggested: Boolean,
    ) {
        state =
            if (suggested) {
                invalidateSuggestions()
                state.copy(suggestions = state.suggestions.replacing(coordinate, current))
            } else {
                state.copy(preview = current)
            }
    }

    /** Cancels native work while keeping the progress surface until the result is known. */
    fun cancelInstall() {
        activeInstall?.let {
            state = state.copy(cancelling = true)
            it.cancel()
        }
    }

    /** Cancels an unfinished install when its UI or account owner disappears. */
    fun close() {
        closed = true
        pendingSuggestionLoad = false
        suggestionReads++
        cancelInstall()
    }

    /** Uninstalls the snapshot while retaining the discovered metadata and sent messages. */
    suspend fun remove() {
        val set = state.preview ?: return
        operate(set) {
            backend.remove(set.coordinate)
            libraryChanged()
            state = state.copy(preview = backend.current(set.coordinate))
            refresh()
        }
    }

    /** Rereads the list for the current search. Results apply in start order, so an older read cannot land last. */
    private suspend fun refresh() {
        val read = ++reads
        val sets = backend.sets(search)
        if (read > appliedRead) {
            appliedRead = read
            state = state.copy(sets = sets, searched = search != null)
        }
    }

    /**
     * Runs one install, polling MDK's progress until it finishes, and cancels it if this coroutine is cancelled. A
     * suggestion [row] shows the progress in place.
     */
    private suspend fun installWithProgress(
        set: EmojiSetFfi,
        row: String?,
    ): EmojiSetInstallResultFfi =
        backend.newInstall().use { install ->
            activeInstall = install
            try {
                // Main owns disposal and this handoff, before the first native suspension.
                if (closed) {
                    install.cancel()
                    throw MarmotKitException.EmojiSetInstallCancelled()
                }
                state =
                    state.copy(progress = install.progress(), suggestions = state.suggestions.copy(installing = row))
                coroutineScope {
                    val poll =
                        launch {
                            while (isActive) {
                                delay(PROGRESS_INTERVAL_MS)
                                state = state.copy(progress = install.progress())
                            }
                        }
                    try {
                        install.run(set)
                    } finally {
                        poll.cancel()
                    }
                }
            } catch (cancelled: CancellationException) {
                install.cancel()
                throw cancelled
            } finally {
                activeInstall = null
                val suggestions = state.suggestions.copy(installing = null)
                state = state.copy(progress = null, cancelling = false, suggestions = suggestions)
            }
        }

    /** Runs one operation at a time and maps its failure to a notice. A changed set needs a fresh decision. */
    @Suppress("TooGenericExceptionCaught") // FFI and runtime failures share a retryable presentation.
    private suspend fun operate(
        set: EmojiSetFfi? = null,
        suggested: Boolean = false,
        action: suspend () -> Unit,
    ) {
        if (closed || state.busy) return
        state = state.copy(busy = true, notice = null, installedWithSkips = null)
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: MarmotKitException.EmojiSetChanged) {
            reloadChanged(set, suggested)
        } catch (_: MarmotKitException.EmojiSetInstallCancelled) {
            state = state.copy(notice = EmojiSetNotice.Cancelled)
        } catch (_: MarmotKitException.EmojiSetNotFound) {
            if (suggested && set != null) showVersion(set.coordinate, null, true)
            state = state.copy(notice = EmojiSetNotice.NotFound)
        } catch (_: Exception) {
            state = state.copy(notice = EmojiSetNotice.Error)
        } finally {
            state = state.copy(busy = false)
            releaseHeldSyncNotice()
        }
        runDeferredSuggestionsIfReady()
    }

    /** Runs a deferred opening suggestion read once the blocking operation finishes. */
    private suspend fun runDeferredSuggestionsIfReady() {
        if (!pendingSuggestionLoad || closed || state.searched) return
        if (canLoadSuggestionsNow()) loadSuggestions()
    }

    /** Shows the held sync notice once the list is visible, unless another notice already reports there. */
    private fun releaseHeldSyncNotice() {
        if (state.preview != null || state.busy) return
        if (state.notice == null) state = state.copy(notice = heldSyncNotice)
        heldSyncNotice = null
    }

    /** Never retries the install with a different version without a second user decision. */
    @Suppress("TooGenericExceptionCaught") // Refresh failure must not make the old version actionable again.
    private suspend fun reloadChanged(
        set: EmojiSetFfi?,
        suggested: Boolean,
    ) {
        state = state.copy(preview = state.preview.takeIf { suggested }, notice = EmojiSetNotice.Changed)
        try {
            val current = set?.let { backend.current(it.coordinate) }
            if (set != null) showVersion(set.coordinate, current, suggested)
            refresh()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (suggested && set != null) showVersion(set.coordinate, null, true)
            // Keep the changed-version notice and require reopening the set.
        }
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 200L
    }
}
