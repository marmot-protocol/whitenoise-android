package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.StickerFfi
import dev.ipf.marmotkit.StickerPackFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.media.PresentationMemoryTrim
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URLDecoder

/** Sticker image caching and the pack library's loading, discovery and sync rules. */
class StickersTest {
    private fun cache(
        scope: CoroutineScope,
        load: suspend (StickerKey) -> LoadedSticker<String>?,
    ) = StickerAssetCache(scope, load = load, maxBytes = 1_000, sizeOf = { 1 })

    private fun library(
        packs: suspend (Boolean, String?) -> List<StickerPackFfi> = { _, _ -> emptyList() },
        syncPacks: suspend () -> Unit = {},
        fetchPack: suspend (String) -> StickerPackFfi = { error("unused") },
        installPack: suspend (String) -> StickerPackFfi = { error("unused") },
        uninstallPack: suspend (String) -> Unit = { error("unused") },
        packShareLink: suspend (String) -> String? = { null },
    ) = StickerLibrary(packs, syncPacks, fetchPack, installPack, uninstallPack, packShareLink)

    private fun installedPack(id: String = "a") = pack(id, installed = true)

    private suspend fun TestScope.staleReadOnUninstall(second: suspend () -> List<StickerPackFfi>): StickerLibrary {
        val staleRead = CompletableDeferred<Unit>()
        var reads = 0
        val lib =
            library(
                packs = { _, _ ->
                    when (++reads) {
                        1 -> listOf(installedPack())
                        2 -> staleRead.await().let { second() }
                        else -> emptyList()
                    }
                },
                uninstallPack = {},
            )
        lib.loadInstalledIfNeeded()
        val stale = async { lib.reloadInstalled() }
        runCurrent()
        lib.uninstall(pack("a"))
        staleRead.complete(Unit)
        stale.await()
        return lib
    }

    @Test
    fun concurrentRequestsShareOneDownloadAndTheResultIsCached() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            var loads = 0
            val cache =
                cache(backgroundScope) { key ->
                    loads++
                    gate.await()
                    LoadedSticker("image", sticker(key.shortcode))
                }
            val first = async { cache.image(KEY) }
            val second = async { cache.image(KEY) }
            runCurrent()
            gate.complete(Unit)
            assertSame(first.await(), second.await())
            assertEquals("image", cache.cached(KEY)?.image)
            assertSame(first.await(), cache.image(KEY))
            assertEquals(1, loads)
        }

    @Test
    fun aFailedStickerStaysFailedUntilAnExplicitRetry() =
        runTest {
            var loads = 0
            var fail = true
            val cache =
                cache(backgroundScope) { key ->
                    loads++
                    if (fail) error("offline") else LoadedSticker("image", sticker(key.shortcode))
                }
            assertNull(cache.image(KEY))
            assertTrue(cache.hasFailed(KEY))
            assertNull(cache.image(KEY))
            assertEquals(1, loads)
            fail = false
            assertEquals("image", cache.retry(KEY)?.image)
            assertFalse(cache.hasFailed(KEY))
            assertEquals(2, loads)
        }

    @Test
    fun rememberedFailuresAreBoundedAndTheOldestIsTriedAgain() =
        runTest {
            var loads = 0
            val cache = cache(backgroundScope) { null.also { loads++ } }
            val keys = (0 until 300).map { KEY.copy(shortcode = "s$it") }
            keys.forEach { assertNull(cache.image(it)) }
            assertEquals(256, cache.failureCount)
            assertFalse("the oldest failure was kept", cache.hasFailed(keys.first()))
            assertTrue("the newest failure was dropped", cache.hasFailed(keys.last()))
            assertNull(cache.image(keys.last()))
            assertEquals("a kept failure re-dialed", 300, loads)
            assertNull(cache.image(keys.first()))
            assertEquals("an evicted failure is tried again", 301, loads)
        }

    @Test
    fun aDownloadWhoseCallerLeftStillLandsInTheCache() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val cache =
                cache(backgroundScope) { key ->
                    gate.await()
                    LoadedSticker("image", sticker(key.shortcode))
                }
            val caller = async { cache.image(KEY) }
            runCurrent()
            caller.cancel()
            gate.complete(Unit)
            runCurrent()
            assertEquals("image", cache.cached(KEY)?.image)
        }

    @Test
    fun aDownloadCancelledWithItsAccountLeavesNoStaleEntry() =
        runTest {
            val gate = CompletableDeferred<Unit>()
            val accountScope = CoroutineScope(coroutineContext + Job())
            var loads = 0
            val cache =
                cache(accountScope) { key ->
                    loads++
                    gate.await()
                    LoadedSticker("image", sticker(key.shortcode))
                }
            val caller = async { runCatching { cache.image(KEY) } }
            runCurrent()
            accountScope.cancel()
            runCurrent()
            assertTrue(caller.await().exceptionOrNull() is CancellationException)
            assertEquals(0, cache.downloadsInFlight)
            assertEquals(1, loads)
        }

    @Test
    fun memoryTrimDropsDecodedStickers() =
        runTest {
            val images = StickerImages<String>(capacity = 1_000) { 1 }
            val load: suspend (StickerKey) -> LoadedSticker<String> = { LoadedSticker("image", sticker(it.shortcode)) }
            val cache = StickerAssetCache(backgroundScope, load = load, images = images)
            cache.image(KEY)
            images.trimMemory(PresentationMemoryTrim.WARM)
            assertEquals("image", cache.cached(KEY)?.image)
            images.trimMemory(PresentationMemoryTrim.EMPTY)
            assertNull(cache.cached(KEY))
        }

    @Test
    fun accountsShareOneImageBudget() =
        runTest {
            val images = StickerImages<String>(capacity = 2) { 1 }

            fun cacheFor(account: String) =
                StickerAssetCache(
                    backgroundScope,
                    load = { LoadedSticker("$account-${it.shortcode}", sticker(it.shortcode)) },
                    images = images,
                    account = account,
                )
            val idle = cacheFor("idle")
            val active = cacheFor("active")
            val other = KEY.copy(shortcode = "other")
            idle.image(KEY)
            idle.image(other)
            assertEquals("active-wave", active.image(KEY)?.image)
            assertEquals(2L, images.residentBytes())
            assertNull("the least recently used image gives way", idle.cached(KEY))
            assertEquals("idle-other", idle.cached(other)?.image)
            images.forget("idle")
            assertNull(idle.cached(other))
            assertEquals("active-wave", active.cached(KEY)?.image)
            images.trimMemory(PresentationMemoryTrim.EMPTY)
            assertNull(active.cached(KEY))
        }

    @Test
    fun aFailedInstalledReadStillSettlesTheLibrary() =
        runTest {
            val lib = library(packs = { _, _ -> error("offline") })
            assertFalse(lib.hasTriedInstalled)
            lib.loadInstalledIfNeeded()
            assertTrue(lib.hasTriedInstalled)
            assertFalse(lib.hasLoadedInstalled)
        }

    @Test
    fun aFailedInstalledReadIsReportedUntilARetrySucceeds() =
        runTest {
            var fail = true
            val lib = library(packs = { _, _ -> if (fail) error("offline") else listOf(installedPack()) })
            lib.loadInstalledIfNeeded()
            assertTrue(lib.installedReadFailed)
            fail = false
            lib.reloadInstalled()
            assertFalse(lib.installedReadFailed)
            assertTrue(lib.hasLoadedInstalled)
            assertTrue(lib.isInstalled(coordinate("a")))
        }

    @Test
    fun anUninstalledPackIsDroppedEvenWhenTheRereadFails() =
        runTest {
            var fail = false
            val lib =
                library(
                    packs = { _, _ -> if (fail) error("offline") else listOf(installedPack()) },
                    uninstallPack = { fail = true },
                )
            lib.loadInstalledIfNeeded()
            assertTrue(lib.isInstalled(coordinate("a")))
            lib.uninstall(pack("a"))
            assertFalse(lib.isInstalled(coordinate("a")))
            assertTrue(lib.installedReadFailed)
        }

    @Test
    fun aReadThatStartedBeforeAnUninstallCannotRestoreThePack() =
        runTest {
            val lib = staleReadOnUninstall { listOf(installedPack()) }
            assertFalse(lib.isInstalled(coordinate("a")))
        }

    @Test
    fun aFailureFromAReadThatStartedBeforeAnUninstallIsNotReported() =
        runTest {
            val lib = staleReadOnUninstall { error("relay timeout") }
            assertFalse(lib.installedReadFailed)
            assertFalse(lib.isInstalled(coordinate("a")))
        }

    @Test
    fun anOlderFailedReadCannotReplaceANewerSuccessfulOne() =
        runTest {
            val olderRead = CompletableDeferred<Unit>()
            var reads = 0
            val lib =
                library(
                    packs = { _, _ ->
                        if (++reads == 1) olderRead.await().let { error("relay timeout") } else listOf(installedPack())
                    },
                    uninstallPack = {},
                )
            val older = async { lib.reloadInstalled() }
            runCurrent()
            lib.reloadInstalled()
            assertTrue(lib.isInstalled(coordinate("a")))
            olderRead.complete(Unit)
            older.await()
            assertFalse(lib.installedReadFailed)
            assertTrue(lib.isInstalled(coordinate("a")))
        }

    @Test
    fun anOlderReadAppliesWhenTheNewerReadIsCancelled() =
        runTest {
            val olderRead = CompletableDeferred<Unit>()
            val newerRead = CompletableDeferred<Unit>()
            var reads = 0
            val lib =
                library(
                    packs = { _, _ ->
                        when (++reads) {
                            1 -> olderRead.await()
                            2 -> newerRead.await()
                        }
                        listOf(installedPack())
                    },
                    uninstallPack = {},
                )
            val older = async { lib.reloadInstalled() }
            runCurrent()
            val newer = async { lib.reloadInstalled() }
            runCurrent()
            newer.cancel()
            runCurrent()
            olderRead.complete(Unit)
            older.await()
            assertTrue(lib.hasLoadedInstalled)
            assertTrue(lib.isInstalled(coordinate("a")))
        }

    @Test
    fun aFailedUninstallKeepsThePackInstalled() =
        runTest {
            val lib = library(packs = { _, _ -> listOf(installedPack()) }, uninstallPack = { error("storage") })
            lib.loadInstalledIfNeeded()
            assertTrue(runCatching { lib.uninstall(pack("a")) }.isFailure)
            assertTrue(lib.isInstalled(coordinate("a")))
        }

    @Test
    fun discoveryHidesInstalledAndEmptyPacksAndInstallRefreshesTheList() =
        runTest {
            val installed = mutableListOf(installedPack())
            val cached = listOf(pack("a"), pack("b"), pack("c", stickers = emptyList()))
            val lib =
                library(
                    packs = { installedOnly, _ -> if (installedOnly) installed.toList() else cached },
                    installPack = { input -> installedPack(input.substringAfterLast(':')).also { installed += it } },
                    uninstallPack = { input -> installed.removeAll { it.coordinate == input } },
                )
            lib.loadInstalledIfNeeded()
            assertTrue(lib.isInstalled(coordinate("a")))
            assertEquals(listOf(coordinate("b")), lib.discover("").map { it.coordinate })
            lib.install(pack("b"))
            assertTrue(lib.isInstalled(coordinate("b")))
            assertEquals(emptyList<String>(), lib.discover("").map { it.coordinate })
            lib.uninstall(pack("a"))
            assertFalse(lib.isInstalled(coordinate("a")))
        }

    @Test
    fun relaySyncRunsOncePerLibraryUnlessForced() =
        runTest {
            var syncs = 0
            val lib = library(syncPacks = { syncs++ })
            lib.sync()
            lib.sync()
            assertEquals(1, syncs)
            lib.sync(force = true)
            assertEquals(2, syncs)
        }

    @Test
    fun installAsksTheRelayHintsThePackWasOpenedFrom() =
        runTest {
            val link = "https://sonarprivacy.xyz/stickers?a=${coordinate("linked")}&relay=wss%3A%2F%2Frelay.example"
            val inputs = mutableListOf<String>()
            val lib =
                library(
                    fetchPack = { pack("linked") },
                    installPack = { input ->
                        inputs += input
                        installedPack(input.substringAfter("a=").substringBefore('&').substringAfterLast(':'))
                    },
                )
            lib.install(lib.lookUp(link))
            lib.install(pack("browsed"))
            assertEquals(listOf(link, coordinate("browsed")), inputs)
        }

    @Test
    fun shareLinkComesFromMdkForThePackCoordinate() =
        runTest {
            fun withLink(link: String?) = library(packShareLink = { c -> link?.let { "$it?a=$c" } })
            assertEquals("https://share?a=${coordinate("a")}", withLink("https://share").shareLink(pack("a")))
            assertEquals(null, withLink(null).shareLink(pack("a")))
        }

    @Test
    fun whiteNoisePacksAreFetchedThroughItsRelaysAndInstallOnlyOnAdd() =
        runTest {
            val lookups = mutableListOf<String>()
            val installs = mutableListOf<String>()
            val lib =
                library(
                    fetchPack = { input -> packAt(linkedCoordinate(input)).also { lookups += input } },
                    installPack = { input ->
                        installs += input
                        packAt(linkedCoordinate(input), installed = true)
                    },
                )
            val offered = lib.whiteNoisePacks()
            val links = WhiteNoiseStickerPacks.coordinates.map(WhiteNoiseStickerPacks::link)
            assertEquals(WhiteNoiseStickerPacks.coordinates, offered.map { it.coordinate })
            assertEquals(links, lookups)
            assertEquals(emptyList<String>(), installs)
            lib.install(offered.first())
            assertEquals(links.take(1), installs)
        }

    @Test
    fun installedOrUnreachableWhiteNoisePacksAreLeftOut() =
        runTest {
            val (originals, marmot) = WhiteNoiseStickerPacks.coordinates
            val lib =
                library(
                    packs = { _, _ -> listOf(packAt(originals, installed = true)) },
                    fetchPack = { input ->
                        check(linkedCoordinate(input) != marmot) { "relay unreachable" }
                        packAt(linkedCoordinate(input))
                    },
                )
            lib.loadInstalledIfNeeded()
            assertEquals(emptyList<StickerPackFfi>(), lib.whiteNoisePacks())
        }

    @Test
    fun whiteNoiseLinksNameEveryBootstrapRelay() {
        for (coordinate in WhiteNoiseStickerPacks.coordinates) {
            val link = URI(WhiteNoiseStickerPacks.link(coordinate))
            val parameters =
                link.rawQuery.split('&').map { part ->
                    val (name, value) = part.split('=', limit = 2)
                    name to URLDecoder.decode(value, "UTF-8")
                }
            assertEquals("https", link.scheme)
            assertEquals(listOf(coordinate), parameters.filter { it.first == "a" }.map { it.second })
            assertEquals(MarmotClient.bootstrapRelays, parameters.filter { it.first == "relay" }.map { it.second })
        }
    }

    private fun linkedCoordinate(link: String): String {
        val encoded = link.substringAfter("a=").substringBefore('&')
        return URLDecoder.decode(encoded, "UTF-8")
    }

    private companion object {
        val KEY = StickerKey(coordinate("pack"), "wave", "ab".repeat(32))

        fun coordinate(id: String) = "30031:${"cd".repeat(32)}:$id"

        fun sticker(shortcode: String): StickerFfi {
            val url = "https://example.invalid/$shortcode.webp"
            return StickerFfi(coordinate("pack"), shortcode, url, "ab".repeat(32), "image/webp", null, null, null, null)
        }

        fun packAt(
            coordinate: String,
            installed: Boolean = false,
        ) = pack(coordinate.substringAfterLast(':'), installed).copy(coordinate = coordinate)

        fun pack(
            id: String,
            installed: Boolean = false,
            stickers: List<StickerFfi> = listOf(sticker("wave")),
        ): StickerPackFfi {
            val author = "cd".repeat(32)
            val event = "ef".repeat(32)
            return StickerPackFfi(coordinate(id), author, id, event, 1uL, id, null, null, stickers, null, installed)
        }
    }
}
