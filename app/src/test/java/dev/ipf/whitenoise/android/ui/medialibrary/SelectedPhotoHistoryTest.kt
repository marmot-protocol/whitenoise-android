package dev.ipf.whitenoise.android.ui.medialibrary

import dev.ipf.marmotkit.AttachmentCategoryFfi
import dev.ipf.marmotkit.AttachmentEntryFfi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Shared photo and file resolution uses loaded history only when its native version still admits it. */
class SelectedPhotoHistoryTest {
    private val rows = (40 downTo 1).map { historyEntry(it) }

    /** Old displayed slots cost one version read each, including after additions. */
    @Test fun loadedPhotosAndFilesResolveWithoutPaging() =
        runTest {
            val photo = historyEntry(2)
            val file = historyEntry(1, category = AttachmentCategoryFfi.FILE)
            val history = (500 downTo 3).map { historyEntry(it) } + listOf(photo, file)
            val source = GroupAttachmentFixture(history, size = 100)
            GroupAttachmentPager(source).use { pager ->
                val selected = tiles(listOf(photo))
                val document = attachmentLibraryTiles(listOf(file), ACCOUNT).files.single()
                val resolvePhotos = pager.selectedPhotoResolver { ACCOUNT }
                val resolveFile = pager.libraryFileResolver { ACCOUNT }

                assertEquals(selected, resolvePhotos(selected))
                assertEquals(5, source.calls)
                assertEquals(document, resolveFile(document))
                assertEquals(10, source.calls)

                pager.refresh()
                while (pager.state.hasMore) pager.loadMore()
                val calls = source.calls
                val versions = source.versionCalls
                assertEquals(selected, resolvePhotos(selected))
                assertEquals(versions + 1, source.versionCalls)
                assertEquals(document, resolveFile(document))
                assertEquals(versions + 2, source.versionCalls)
                source.rows = listOf(historyEntry(501)) + history
                source.additions++
                assertEquals(selected, resolvePhotos(selected))
                assertEquals(versions + 3, source.versionCalls)
                assertEquals(calls, source.calls)
            }
            assertAllHandlesClosed(source)
        }

    /** Even an additions refresh can replace the baseline while the share projects its rows. */
    @Test fun baselineReplacedDuringProjectionFallsBackToCurrentHistory() =
        runTest {
            val source = GroupAttachmentFixture(rows)
            GroupAttachmentPager(source).use { pager ->
                pager.refresh()
                val projected = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                val first = rows.first()
                val resolved =
                    async {
                        pager.projectSlots(setOf(first.slotKey())) { entries ->
                            projected.complete(Unit)
                            resume.await()
                            entries
                        }
                    }
                projected.await()
                source.rows = listOf(historyEntry(41)) + rows
                source.additions++
                pager.refresh()
                val calls = source.calls
                resume.complete(Unit)
                assertEquals(listOf(first), resolved.await())
                assertEquals(calls + 1, source.calls)
            }
            assertAllHandlesClosed(source)
        }

    /** A version returned after owner disposal is closed without borrowing the released baseline. */
    @Test fun closingDuringLoadedSlotVersionReadCancelsTheShareCheck() =
        runTest {
            val source = GroupAttachmentFixture(rows)
            val pager = GroupAttachmentPager(source)
            pager.refresh()
            val checking = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            source.beforeVersion = {
                checking.complete(Unit)
                resume.await()
            }
            val resolve = pager.selectedPhotoResolver { ACCOUNT }
            val failure = async { runCatching { resolve(tiles(rows.take(1))) }.exceptionOrNull() }
            checking.await()
            pager.close()
            resume.complete(Unit)
            assertTrue(failure.await() is CancellationException)
            assertEquals(1, source.calls)
            assertAllHandlesClosed(source)
        }

    /** A gallery disposed during projection never starts a version read against the released owner. */
    @Test fun closingDuringLoadedSlotProjectionSkipsTheVersionRead() =
        runTest {
            val source = GroupAttachmentFixture(rows)
            GroupAttachmentPager(source).use { pager ->
                pager.refresh()
                val projected = CompletableDeferred<Unit>()
                val resume = CompletableDeferred<Unit>()
                val failure =
                    async {
                        runCatching {
                            pager.projectSlots(setOf(rows.first().slotKey())) { entries ->
                                projected.complete(Unit)
                                resume.await()
                                entries
                            }
                        }.exceptionOrNull()
                    }
                projected.await()
                pager.close()
                resume.complete(Unit)
                assertTrue(failure.await() is CancellationException)
                assertEquals(0, source.versionCalls)
            }
            assertAllHandlesClosed(source)
        }

    /** While a refresh has emptied the gallery to reload it, the selected photos still resolve. */
    @Test fun aReloadingGalleryStillResolvesItsSelectedPhotos() =
        runTest {
            val source = GroupAttachmentFixture(rows)
            val pager = GroupAttachmentPager(source)
            pager.refresh()
            val selected = tiles(rows.take(2))
            val reached = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            var hold = true
            source.beforePage = {
                if (hold) {
                    hold = false
                    reached.complete(Unit)
                    release.await()
                }
            }
            source.rows = listOf(historyEntry(41)) + rows
            source.additions++
            val refreshing = async { pager.refresh() }
            reached.await()
            assertTrue(pager.state.entries.isEmpty())
            val current = pager.selectedPhotoResolver { ACCOUNT }(selected)
            assertEquals(emptyList<SharedMediaTile>(), unavailableSelectedPhotos(selected, current))
            release.complete(Unit)
            refreshing.await()
        }

    /** A photo on a page the gallery doesn't hold, as after a restart keeps only the first page, still resolves. */
    @Test fun aPhotoBeyondTheLoadedPagesStillResolves() =
        runTest {
            val source = GroupAttachmentFixture(rows)
            val pager = GroupAttachmentPager(source)
            pager.refresh()
            val selected = tiles(listOf(rows[30]))
            val current = pager.selectedPhotoResolver { ACCOUNT }(selected)
            assertEquals(emptyList<SharedMediaTile>(), unavailableSelectedPhotos(selected, current))
            assertEquals(13, pager.state.entries.size)
        }

    /** A photo MDK no longer lists is reported unavailable. */
    @Test fun aPhotoGoneFromHistoryIsUnavailable() =
        runTest {
            val source = GroupAttachmentFixture(rows)
            val pager = GroupAttachmentPager(source)
            val selected = tiles(listOf(rows[2], rows[5]))
            source.rows = rows - rows[5]
            source.removals++
            val current = pager.selectedPhotoResolver { ACCOUNT }(selected)
            assertEquals(tiles(listOf(rows[5])), unavailableSelectedPhotos(selected, current))
        }

    /** The read stops at the page that completes the selection instead of draining the history. */
    @Test fun theReadStopsOnceEverySelectedPhotoIsFound() =
        runTest {
            val source = GroupAttachmentFixture(rows)
            val pager = GroupAttachmentPager(source)
            pager.selectedPhotoResolver { ACCOUNT }(tiles(rows.take(3)))
            assertEquals(1, source.calls)
            assertAllHandlesClosed(source)
        }

    /** A removal between pages restarts the read from the head once, and every native handle is released. */
    @Test fun aRemovalDuringTheReadStartsOver() =
        runTest {
            val source = GroupAttachmentFixture(rows)
            val pager = GroupAttachmentPager(source)
            val selected = tiles(listOf(rows[20]))
            source.beforePage = {
                if (source.calls == 2) {
                    source.rows = rows - rows[0]
                    source.removals++
                }
            }
            val current = pager.selectedPhotoResolver { ACCOUNT }(selected)
            assertEquals(emptyList<SharedMediaTile>(), unavailableSelectedPhotos(selected, current))
            assertAllHandlesClosed(source)
        }

    /** A removal while the found photos are projected reads the history again, so the removed photo is reported. */
    @Test fun aRemovalWhileProjectingStartsOver() =
        runTest {
            val source = GroupAttachmentFixture(rows)
            val pager = GroupAttachmentPager(source)
            val selected = tiles(listOf(rows[2], rows[5]))
            // Version read 1 is the baseline and 2 the recheck after projection, so the removal lands mid-projection.
            source.beforeVersion = {
                if (source.versionCalls == 2) {
                    source.rows = rows - rows[5]
                    source.removals++
                }
            }
            val current = pager.selectedPhotoResolver { ACCOUNT }(selected)
            assertEquals(tiles(listOf(rows[5])), unavailableSelectedPhotos(selected, current))
            assertEquals(4, source.versionCalls)
            assertAllHandlesClosed(source)
        }

    /** A new photo between pages keeps the read going, since additions never remove a selected slot. */
    @Test fun anAdditionDuringTheReadDoesNotStartOver() =
        runTest {
            val source = GroupAttachmentFixture(rows)
            val pager = GroupAttachmentPager(source)
            val selected = tiles(listOf(rows[20]))
            source.beforePage = {
                if (source.calls == 2) {
                    source.rows = listOf(historyEntry(41)) + rows
                    source.additions++
                }
            }
            val current = pager.selectedPhotoResolver { ACCOUNT }(selected)
            assertEquals(emptyList<SharedMediaTile>(), unavailableSelectedPhotos(selected, current))
            assertEquals(2, source.calls)
        }

    /** A history that keeps changing fails the check instead of reporting present photos as removed. */
    @Test fun aHistoryThatKeepsChangingFailsTheCheck() =
        runTest {
            val source = GroupAttachmentFixture(rows)
            val pager = GroupAttachmentPager(source)
            source.beforePage = { source.removals++ }
            val resolve = pager.selectedPhotoResolver { ACCOUNT }
            val failure = runCatching { resolve(tiles(rows.take(1))) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertAllHandlesClosed(source)
        }

    /** A gallery that closed, for example on an account switch, cancels the read. */
    @Test fun aClosedGalleryCancelsTheRead() =
        runTest {
            val source = GroupAttachmentFixture(rows)
            val pager = GroupAttachmentPager(source)
            pager.close()
            val resolve = pager.selectedPhotoResolver { ACCOUNT }
            val failure = runCatching { resolve(tiles(rows.take(1))) }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(0, source.calls)
        }

    /** The gallery tiles a user would have selected for [entries]. */
    private fun tiles(entries: List<AttachmentEntryFfi>) = attachmentLibraryTiles(entries, ACCOUNT).visuals

    private companion object {
        const val ACCOUNT = "account"
    }
}
