package dev.ipf.whitenoise.android.share

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Live composer shelf URIs passed to [ImportedShareShelf]; null [documentUris] keeps legacy flat persistence. */
internal data class ImportedShareShelfProjection(
    val uris: List<Uri>,
    val documentUris: List<Uri>? = null,
)

/** Restores the captured intake shelf before enabling persistence of the host's updated URI projection. */
@Suppress("FunctionNaming")
@Composable
internal fun ImportedShareShelf(
    account: String,
    group: String,
    uris: List<Uri>,
    revision: Int,
    restore: (Result<ShareStreamStaging>) -> Unit,
) = ImportedShareShelf(account, group, ImportedShareShelfProjection(uris), revision, restore)

/** Restores the captured intake shelf and persists both owned URIs and their document-shelf classification. */
@Suppress("FunctionNaming")
@Composable
internal fun ImportedShareShelf(
    account: String,
    group: String,
    projection: ImportedShareShelfProjection,
    revision: Int,
    restore: (Result<ShareStreamStaging>) -> Unit,
) {
    if (account.isBlank() || group.isBlank()) return
    val currentUris by rememberUpdatedState(projection.uris)
    val currentRestore by rememberUpdatedState(restore)
    val context = LocalContext.current
    var loadedRevision by remember(account, group) { mutableStateOf<Int?>(null) }
    var previous by remember(account, group) { mutableStateOf<List<Uri>>(emptyList()) }
    val files = remember(context) { PrivateShareFiles(context) }
    LaunchedEffect(account, group, revision) {
        val baseline = if (loadedRevision == null) projection.uris.filter(files::owns) else previous
        val retained =
            runCatchingCancellable {
                withContext(Dispatchers.IO) {
                    files.cleanStale()
                    files.leases.loadShelfSnapshot(account, group).toStaging { shareResolveMime(context, it) }
                }
            }
        retained.onSuccess {
            previous = it.mediaUris + it.documentUris
        }
        currentRestore(
            retained.map { staging ->
                // A completed disk read must not undo a removal made while it was in flight.
                val removed = baseline.toSet() - currentUris.toSet()
                ShareStreamStaging(
                    staging.mediaUris.filterNot { it in removed },
                    staging.documentUris.filterNot { it in removed },
                )
            },
        )
        // The host must apply restored URIs before a recomposition can persist its shelf projection.
        retained.onSuccess { loadedRevision = revision }
    }
    // Bind the write gate to this composition's URI projection. An initial empty projection must
    // not become eligible merely because a faster restore has changed the live state before launch.
    val renderedLoadedRevision = loadedRevision
    LaunchedEffect(account, group, renderedLoadedRevision, revision, projection) {
        if (renderedLoadedRevision == revision) {
            val owned = projection.uris.filter(files::owns)
            val ownedDocs = projection.documentUris?.filter(files::owns)?.toSet()
            val prior = previous
            runCatchingCancellable {
                withContext(Dispatchers.IO) { files.leases.changeShelf(account, group, prior, owned, ownedDocs) }
            }.onSuccess { previous = owned }
                .onFailure { currentRestore(Result.failure(it)) }
        }
    }
}
