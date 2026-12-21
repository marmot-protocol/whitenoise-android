package dev.ipf.whitenoise.android.ui.group

import dev.ipf.marmotkit.AppBlobEndpointFfi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupMediaServerDraftTest {
    /** Bare hostnames and host:port inputs automatically receive an https:// prefix. */
    @Test
    fun prefixesHttpsForBareHostAndHostWithPort() {
        val draft = GroupMediaServerDraft.fromEndpoints(listOf(blossom("https://blossom.divine.video")))
        val addedHost = draft.add("blossom.example") as MediaServerAddResult.Added
        assertEquals("https://blossom.example", addedHost.entry.baseUrl)
        assertEquals(BLOSSOM_LOCATOR_KIND_V1, addedHost.entry.locatorKind)

        val addedPort = addedHost.draft.add("Blossom.Example:8443/media/") as MediaServerAddResult.Added
        assertEquals("https://blossom.example:8443/media/", addedPort.entry.baseUrl)
    }

    /** Scheme comparison is case-insensitive and rejects non-https schemes. */
    @Test
    fun schemeIsCaseInsensitiveAndRejectsNonHttps() {
        val draft = GroupMediaServerDraft.fromEndpoints(listOf(blossom("https://blossom.divine.video")))
        val upper = draft.add("HTTPS://Blossom.Example:443/") as MediaServerAddResult.Added
        assertEquals("https://blossom.example/", upper.entry.baseUrl)

        assertEquals(MediaServerAddResult.Rejected(MediaServerAddError.NonHttps), draft.add("http://blossom.example"))
        assertEquals(MediaServerAddResult.Rejected(MediaServerAddError.NonHttps), draft.add("HTTP://blossom.example"))
        assertEquals(MediaServerAddResult.Rejected(MediaServerAddError.NonHttps), draft.add("ftp://blossom.example"))
    }

    /** Rejects userinfo, query, fragment, missing hosts, invalid ports, and >2048 UTF-8 byte URLs. */
    @Test
    fun rejectsCredentialsQueryFragmentMissingHostBadPortsAndOverlongUtf8() {
        val draft = GroupMediaServerDraft.fromEndpoints(listOf(blossom("https://blossom.divine.video")))
        val invalidInputs =
            listOf(
                "",
                "   ",
                "https://user:pass@blossom.example",
                "https://blossom.example?x=1",
                "https://blossom.example#frag",
                "https://",
                "https:///only-path",
                "https://blossom.example:",
                "https://blossom.example:0",
                "https://blossom.example:65536",
                "https://blossom.example:abc",
                "https://[fe80::1%25eth0]",
                "https://[fe80::1%eth0]",
                "https://blossom.example/\u202Egpj.exe",
                "https://blossom.example/\u2066a\u2069",
                "https://blossom.example/\u061Cpath",
                "https://blossom.example/\u200Epath",
                "https://blossom.example/\u0007bell",
                "https://blossom.example/" + "a".repeat(2040),
                // Under 2048 UTF-16 chars, but over 2048 UTF-8 bytes (each 'é' is 2 UTF-8 bytes).
                "https://blossom.example/" + "é".repeat(1020),
            )
        invalidInputs.forEach { input ->
            assertEquals(
                "Expected Invalid for '$input'",
                MediaServerAddResult.Rejected(MediaServerAddError.Invalid),
                draft.add(input),
            )
        }
    }

    /** Converts internationalized domain names to lowercase ASCII via IDN.toASCII. */
    @Test
    fun normalizesIdnHostsToAscii() {
        val draft = GroupMediaServerDraft.fromEndpoints(listOf(blossom("https://blossom.divine.video")))
        val result = draft.add("https://Bücher.example/files") as MediaServerAddResult.Added
        assertEquals("https://xn--bcher-kva.example/files", result.entry.baseUrl)
    }

    /** Duplicate detection collapses scheme/host case, default :443 port, and trailing slashes. */
    @Test
    fun rejectsDuplicatesByCaseDefaultPortAndTrailingSlash() {
        val draft = GroupMediaServerDraft.fromEndpoints(listOf(blossom("https://blossom.example/")))
        assertEquals(
            MediaServerAddResult.Rejected(MediaServerAddError.Duplicate),
            draft.add("https://blossom.example"),
        )
        assertEquals(
            MediaServerAddResult.Rejected(MediaServerAddError.Duplicate),
            draft.add("HTTPS://BLOSSOM.EXAMPLE:443/"),
        )
        assertEquals(
            MediaServerAddResult.Rejected(MediaServerAddError.Duplicate),
            draft.add("blossom.example"),
        )
    }

    /** Enforces MDK's 16-endpoint maximum on the draft. */
    @Test
    fun capsDraftAtSixteenServers() {
        val committed = (1..MAX_GROUP_MEDIA_SERVERS).map { blossom("https://s$it.example") }
        val draft = GroupMediaServerDraft.fromEndpoints(committed)
        assertTrue(draft.isFull)
        assertEquals(
            MediaServerAddResult.Rejected(MediaServerAddError.Full),
            draft.add("https://s17.example"),
        )
    }

    /** Prevents removing the last server and lets editable entries be removed when non-Blossom entries remain. */
    @Test
    fun blocksRemovingLastEditableServerAndProtectsNonBlossomKinds() {
        val single = GroupMediaServerDraft.fromEndpoints(listOf(blossom("https://one.example")))
        assertFalse(single.canRemove(0))
        assertEquals(single, single.removeAt(0))

        val customOnly =
            GroupMediaServerDraft.fromEndpoints(
                listOf(AppBlobEndpointFfi("custom-blob-v1", "https://custom.example")),
            )
        val withAdded = (customOnly.add("https://typo.example") as MediaServerAddResult.Added).draft
        assertFalse("non-blossom endpoint is never offered for removal", withAdded.canRemove(0))
        assertTrue("newly added Blossom server can be removed while custom server remains", withAdded.canRemove(1))
        assertEquals(customOnly, withAdded.removeAt(1))
    }

    /** Preserves each draft entry's own locatorKind even if committed concurrently changes that URL's kind. */
    @Test
    fun toEndpointsPreservesDraftLocatorKindAgainstConcurrentCommittedChanges() {
        val draft =
            GroupMediaServerDraft(
                listOf(
                    GroupMediaServerEntry(BLOSSOM_LOCATOR_KIND_V1, "https://b.example"),
                    GroupMediaServerEntry("custom-v2", "https://c.example"),
                ),
            )
        assertEquals(
            listOf(
                AppBlobEndpointFfi(BLOSSOM_LOCATOR_KIND_V1, "https://b.example"),
                AppBlobEndpointFfi("custom-v2", "https://c.example"),
            ),
            draft.toEndpoints(),
        )
    }

    /** Percent-encodes non-ASCII paths, uppercases `%xx` escapes, and enforces the 2048-byte encoded cap. */
    @Test
    fun percentEncodesNonAsciiPathsForDeduplicationAndByteCap() {
        val draft = GroupMediaServerDraft.fromEndpoints(listOf(blossom("https://blossom.divine.video")))
        val added = draft.add("https://example.com/café") as MediaServerAddResult.Added
        assertEquals("https://example.com/caf%C3%A9", added.entry.baseUrl)
        assertEquals(
            MediaServerAddResult.Rejected(MediaServerAddError.Duplicate),
            added.draft.add("https://example.com/caf%C3%A9"),
        )
        assertEquals(
            MediaServerAddResult.Rejected(MediaServerAddError.Duplicate),
            added.draft.add("https://example.com/caf%c3%a9"),
        )
        val lowerEscape = draft.add("https://example.com/a%2fb") as MediaServerAddResult.Added
        assertEquals("https://example.com/a%2Fb", lowerEscape.entry.baseUrl)
        // 500 x 'é' is 1000 raw UTF-8 bytes (<2048), but 3000 bytes after percent-encoding (%C3%A9).
        assertEquals(
            MediaServerAddResult.Rejected(MediaServerAddError.Invalid),
            draft.add("https://example.com/" + "é".repeat(500)),
        )
    }

    /** Blank committed baseUrl entries are ignored consistently by fromEndpoints, diffAgainst, and canSave. */
    @Test
    fun blankCommittedUrlsDoNotProduceSpuriousRemovedDiffOrEnableSave() {
        val committed = listOf(blossom("https://first.example"), blossom("   "), blossom(""))
        val draft = GroupMediaServerDraft.fromEndpoints(committed)
        val diff = draft.diffAgainst(committed)
        assertTrue(diff.added.isEmpty())
        assertTrue(diff.removed.isEmpty())
        assertFalse(diff.orderChanged)
        assertFalse(draft.canSave(committed))
    }

    /** Diffs match exact normalized URLs (including trailing slash) and detect order-only changes. */
    @Test
    fun diffMatchesExactNormalizedUrlsAndDetectsOrderOnlyChanges() {
        val committed =
            listOf(
                blossom("https://first.example/media"),
                blossom("https://second.example"),
            )
        val same = GroupMediaServerDraft.fromEndpoints(committed)
        assertFalse(same.canSave(committed))
        assertFalse(same.diffAgainst(committed).hasChanges)

        val reordered = GroupMediaServerDraft.fromEndpoints(committed.reversed())
        val reorderDiff = reordered.diffAgainst(committed)
        assertTrue(reordered.canSave(committed))
        assertTrue(reorderDiff.added.isEmpty())
        assertTrue(reorderDiff.removed.isEmpty())
        assertTrue(reorderDiff.orderChanged)

        val trailingSlashChanged =
            GroupMediaServerDraft.fromEndpoints(
                listOf(
                    blossom("https://first.example/media/"),
                    blossom("https://second.example"),
                ),
            )
        val slashDiff = trailingSlashChanged.diffAgainst(committed)
        assertEquals(listOf("https://first.example/media/"), slashDiff.added)
        assertEquals(listOf("https://first.example/media"), slashDiff.removed)
        assertFalse(slashDiff.orderChanged)
    }

    /** Default comparison is order-sensitive on Blossom keys and preserves non-Blossom entries. */
    @Test
    fun defaultServersCompareOrderedBlossomKeysAndPreserveNonBlossomEntries() {
        val defaults = listOf("https://blossom.divine.video", "https://blossom.ditto.pub")
        val matching =
            GroupMediaServerDraft.fromEndpoints(
                listOf(
                    blossom("https://blossom.divine.video/"),
                    blossom("https://blossom.ditto.pub/"),
                    AppBlobEndpointFfi("custom-v1", "https://custom.example"),
                ),
            )
        assertTrue(matching.matchesDefaultBlossomServers(defaults))

        val reversed =
            GroupMediaServerDraft.fromEndpoints(
                listOf(
                    blossom("https://blossom.ditto.pub/"),
                    blossom("https://blossom.divine.video/"),
                ),
            )
        assertFalse("order matters for defaults equality", reversed.matchesDefaultBlossomServers(defaults))

        val committed =
            listOf(
                AppBlobEndpointFfi("custom-v1", "https://custom.example"),
                blossom("https://blossom.divine.video/"),
                blossom("https://other.example/"),
            )
        val reset = GroupMediaServerDraft.fromEndpoints(committed).withDefaultBlossomServers(defaults, committed)
        assertEquals(
            listOf(
                AppBlobEndpointFfi("custom-v1", "https://custom.example"),
                AppBlobEndpointFfi(BLOSSOM_LOCATOR_KIND_V1, "https://blossom.divine.video/"),
                AppBlobEndpointFfi(BLOSSOM_LOCATOR_KIND_V1, "https://blossom.ditto.pub"),
            ),
            reset.toEndpoints(),
        )
        assertTrue(reset.matchesDefaultBlossomServers(defaults))
        assertFalse(
            "preserving leading custom server keeps surviving order intact",
            reset.diffAgainst(committed).orderChanged,
        )
    }

    /** Accounts for the 16-server cap in matchesDefaultBlossomServers when preserved entries consume slots. */
    @Test
    fun matchesDefaultBlossomServersRespectsSixteenServerCap() {
        val defaults = listOf("https://blossom.divine.video", "https://blossom.ditto.pub")
        val fifteenCustom = (1..15).map { AppBlobEndpointFfi("custom-v1", "https://c$it.example") }
        val draft15 = GroupMediaServerDraft.fromEndpoints(fifteenCustom + blossom("https://blossom.divine.video"))
        assertTrue("1 available slot matches first default", draft15.matchesDefaultBlossomServers(defaults))

        val sixteenCustom = (1..16).map { AppBlobEndpointFfi("custom-v1", "https://c$it.example") }
        val draft16 = GroupMediaServerDraft.fromEndpoints(sixteenCustom)
        assertTrue("0 available slots hides Use default servers", draft16.matchesDefaultBlossomServers(defaults))
    }

    /** Accepts valid bracketed IPv6 literals without zone IDs. */
    @Test
    fun acceptsValidIpv6LiteralWithoutZoneId() {
        val draft = GroupMediaServerDraft.fromEndpoints(listOf(blossom("https://blossom.divine.video")))
        val added = draft.add("https://[2001:DB8::1]:8443/media") as MediaServerAddResult.Added
        assertEquals("https://[2001:db8::1]:8443/media", added.entry.baseUrl)
    }

    /** Wraps URLs in Unicode LTR isolate marks and strips embedded BiDi and ISO control characters. */
    @Test
    fun formatLtrUrlWrapsInUnicodeLtrIsolatesAndStripsControlAndBidiChars() {
        assertEquals("\u2066https://blossom.example:8443/\u2069", formatLtrUrl("https://blossom.example:8443/"))
        val spoofed = "https://blossom.example/\u2069\u202Egpj.exe\u061C\u200E\u200F\u2066\u0007\n\u007F"
        assertEquals("\u2066https://blossom.example/gpj.exe\u2069", formatLtrUrl(spoofed))
    }

    /** Creates a `blossom-v1` FFI endpoint fixture. */
    private fun blossom(url: String) = AppBlobEndpointFfi(BLOSSOM_LOCATOR_KIND_V1, url)
}
