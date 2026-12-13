package dev.ipf.whitenoise.android.state

import dev.ipf.whitenoise.android.core.ContactsFileCodec
import dev.ipf.whitenoise.android.core.ContactsFileFormat
import dev.ipf.whitenoise.android.core.ContactsFileParseResult
import dev.ipf.whitenoise.android.core.ContactsFileRow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets

class ContactsImportExportTest {
    private val ownHex = "0".repeat(64)
    private val aliceHex = "a".repeat(64)
    private val bobHex = "b".repeat(64)
    private val carolHex = "c".repeat(64)
    private val daveHex = "d".repeat(64)

    private val hexBySpelling =
        mapOf(
            "npub1alice" + "q".repeat(49) to aliceHex,
            "nprofile1alice" + "q".repeat(45) to aliceHex,
            aliceHex to aliceHex,
            "npub1bob" + "p".repeat(51) to bobHex,
            bobHex to bobHex,
            "npub1carol" + "r".repeat(49) to carolHex,
            carolHex to carolHex,
            "npub1dave" + "s".repeat(50) to daveHex,
            daveHex to daveHex,
            "npub1own" + "0".repeat(51) to ownHex,
            ownHex to ownHex,
        )

    private val npubByHex =
        mapOf(
            aliceHex to "npub1alice" + "q".repeat(49),
            bobHex to "npub1bob" + "p".repeat(51),
            carolHex to "npub1carol" + "r".repeat(49),
            daveHex to "npub1dave" + "s".repeat(50),
            ownHex to "npub1own" + "0".repeat(51),
        )

    private val testAccount =
        ContactsImportAccount(
            accountRef = "acct-1",
            accountIdHex = ownHex,
            displayName = "Mubarak",
            shortNpub = "npub1own0…0000",
        )

    @Test
    fun `normalize rejects secret keys non-profile entities and mixed-case bech32`() {
        assertNull(normalizeContactPublicKeyCandidate("nsec1" + "a".repeat(58)))
        assertNull(normalizeContactPublicKeyCandidate("nostr:nsec1" + "a".repeat(58)))
        assertNull(normalizeContactPublicKeyCandidate("ncryptsec1" + "a".repeat(58)))
        assertNull(normalizeContactPublicKeyCandidate("note1" + "a".repeat(58)))
        assertNull(normalizeContactPublicKeyCandidate("nevent1" + "a".repeat(58)))
        assertNull(normalizeContactPublicKeyCandidate("naddr1" + "a".repeat(58)))
        assertNull(normalizeContactPublicKeyCandidate("Npub1mixedcase"))
        assertNull(normalizeContactPublicKeyCandidate("alice@example.com"))
        assertEquals(aliceHex, normalizeContactPublicKeyCandidate("  " + aliceHex.uppercase() + " "))
        assertEquals(
            "npub1alice" + "q".repeat(49),
            normalizeContactPublicKeyCandidate("NOSTR:NPUB1ALICE" + "Q".repeat(49)),
        )
    }

    @Test
    fun `plan deduplicates duplicate spellings already-followed keys and rejects self and invalid rows`() =
        runTest {
            val resolvedQueries = mutableListOf<String>()
            val ops =
                ContactsImportOperations(
                    resolveAccountIdHex = { raw ->
                        resolvedQueries += raw
                        hexBySpelling[raw]
                    },
                    encodeNpub = { hex -> npubByHex[hex] },
                    loadCurrentFollowHexes = { setOf(bobHex) },
                    followUser = {},
                )
            val rows =
                listOf(
                    ContactsFileRow(1, npubByHex.getValue(aliceHex), informationalName = "Alice"),
                    ContactsFileRow(2, aliceHex.uppercase()),
                    ContactsFileRow(3, "nostr:nprofile1alice" + "q".repeat(45)),
                    ContactsFileRow(4, "@" + npubByHex.getValue(aliceHex).uppercase()),
                    ContactsFileRow(5, npubByHex.getValue(bobHex), informationalName = "Already Followed Bob"),
                    ContactsFileRow(6, npubByHex.getValue(carolHex), informationalNickname = "Carol Nick"),
                    ContactsFileRow(7, ownHex),
                    ContactsFileRow(8, "nsec1" + "z".repeat(58)),
                    ContactsFileRow(9, "not-a-pubkey"),
                    ContactsFileRow(10, null),
                )

            val plan =
                planContactsImport(
                    format = ContactsFileFormat.Csv,
                    account = testAccount,
                    rows = rows,
                    existingFollowHexes = setOf(bobHex),
                    operations = ops,
                )

            assertEquals(listOf(aliceHex, carolHex), plan.newFollows.map { it.accountIdHex })
            assertEquals(listOf("Alice", "Carol Nick"), plan.newFollows.map { it.informationalLabel })
            assertEquals(4, plan.duplicateCount) // 3 duplicate Alice spellings + 1 already-followed Bob
            assertEquals(4, plan.invalidCount) // self + nsec + malformed + null
            assertTrue(resolvedQueries.none { it.startsWith("nsec1") })
        }

    @Test
    fun `partial import failure and retry adds only missing follows`() =
        runTest {
            val liveFollows = mutableSetOf<String>()
            val followedCalls = mutableListOf<String>()
            var failBob = true
            var failCarol = true
            val ops =
                ContactsImportOperations(
                    resolveAccountIdHex = { hexBySpelling[it] },
                    encodeNpub = { npubByHex[it] },
                    loadCurrentFollowHexes = { liveFollows.toSet() },
                    followUser = { npub ->
                        followedCalls += npub
                        val hex = hexBySpelling.getValue(npub)
                        if (hex == bobHex && failBob) throw IllegalStateException("relay timeout")
                        if (hex == carolHex && failCarol) throw IllegalStateException("relay timeout")
                        liveFollows += hex
                    },
                )
            val candidates =
                listOf(
                    ContactsImportCandidate(aliceHex, npubByHex.getValue(aliceHex)),
                    ContactsImportCandidate(bobHex, npubByHex.getValue(bobHex)),
                    ContactsImportCandidate(carolHex, npubByHex.getValue(carolHex)),
                    ContactsImportCandidate(daveHex, npubByHex.getValue(daveHex)),
                )

            val firstOutcome =
                runContactsImport(
                    candidates = candidates,
                    operations = ops,
                    isCurrent = { true },
                    maxConsecutiveFailures = 2,
                ) as ContactsImportRunOutcome.Partial

            assertEquals(1, firstOutcome.addedCount)
            assertEquals(setOf(aliceHex), firstOutcome.completedHexes)
            assertEquals(
                listOf(bobHex, carolHex, daveHex),
                firstOutcome.remainingCandidates.map { it.accountIdHex },
            )

            // Simulate Bob having actually succeeded on the backend right before interruption.
            liveFollows += bobHex
            failBob = false
            failCarol = false
            followedCalls.clear()

            val retryOutcome =
                runContactsImport(
                    candidates = firstOutcome.remainingCandidates,
                    operations = ops,
                    isCurrent = { true },
                    alreadyCompletedHexes = firstOutcome.completedHexes,
                ) as ContactsImportRunOutcome.Completed

            assertEquals(2, retryOutcome.addedCount)
            assertEquals(1, retryOutcome.skippedAlreadyFollowedCount)
            assertEquals(
                listOf(npubByHex.getValue(carolHex), npubByHex.getValue(daveHex)),
                followedCalls,
            )
            assertEquals(setOf(aliceHex, bobHex, carolHex, daveHex), liveFollows)
        }

    @Test
    fun `switching accounts aborts import immediately without following remaining contacts`() =
        runTest {
            var accountStillActive = true
            val followedCalls = mutableListOf<String>()
            val ops =
                ContactsImportOperations(
                    resolveAccountIdHex = { hexBySpelling[it] },
                    encodeNpub = { npubByHex[it] },
                    loadCurrentFollowHexes = { emptySet() },
                    followUser = { npub ->
                        followedCalls += npub
                        accountStillActive = false
                    },
                )
            val candidates =
                listOf(
                    ContactsImportCandidate(aliceHex, npubByHex.getValue(aliceHex)),
                    ContactsImportCandidate(bobHex, npubByHex.getValue(bobHex)),
                )

            val outcome =
                runContactsImport(
                    candidates = candidates,
                    operations = ops,
                    isCurrent = { accountStillActive },
                ) as ContactsImportRunOutcome.Aborted

            assertEquals(1, outcome.addedCount)
            assertEquals(listOf(npubByHex.getValue(aliceHex)), followedCalls)
        }

    @Test
    fun `failed live follow read returns retryable partial outcome without calling followUser`() =
        runTest {
            val followedCalls = mutableListOf<String>()
            val ops =
                ContactsImportOperations(
                    resolveAccountIdHex = { hexBySpelling[it] },
                    encodeNpub = { npubByHex[it] },
                    loadCurrentFollowHexes = { error("SQLite busy") },
                    followUser = { npub -> followedCalls += npub },
                )
            val candidates =
                listOf(
                    ContactsImportCandidate(aliceHex, npubByHex.getValue(aliceHex)),
                    ContactsImportCandidate(bobHex, npubByHex.getValue(bobHex)),
                )

            val outcome =
                runContactsImport(
                    candidates = candidates,
                    operations = ops,
                    isCurrent = { true },
                ) as ContactsImportRunOutcome.Partial

            assertEquals(0, outcome.addedCount)
            assertEquals(candidates, outcome.remainingCandidates)
            assertEquals("SQLite busy", outcome.lastError?.message)
            assertTrue(followedCalls.isEmpty())
        }

    @Test
    fun `export excludes own key carries no private details and round-trips through import planner`() =
        runTest {
            val ops =
                ContactsImportOperations(
                    resolveAccountIdHex = { hexBySpelling[it] },
                    encodeNpub = { npubByHex[it] },
                    loadCurrentFollowHexes = { emptySet() },
                    followUser = {},
                )

            val (csv, csvCount) =
                buildContactsExportPayload(
                    format = ContactsFileFormat.Csv,
                    followHexes = listOf(carolHex, aliceHex, ownHex, aliceHex.uppercase()),
                    ownAccountIdHex = ownHex,
                    encodeNpub = ops.encodeNpub,
                )
            assertEquals(2, csvCount)
            assertFalse(csv.contains(ownHex))
            assertFalse(csv.contains("npub1own"))
            assertFalse(csv.contains("true"))

            val parsedCsv =
                ContactsFileCodec.parse(csv.toByteArray(StandardCharsets.UTF_8)) as ContactsFileParseResult.Parsed
            val reimportPlan =
                planContactsImport(
                    format = parsedCsv.format,
                    account = testAccount,
                    rows = parsedCsv.rows,
                    existingFollowHexes = emptySet(),
                    operations = ops,
                )
            assertEquals(listOf(aliceHex, carolHex), reimportPlan.newFollows.map { it.accountIdHex })
            assertEquals(0, reimportPlan.duplicateCount)
            assertEquals(0, reimportPlan.invalidCount)
            assertTrue(reimportPlan.newFollows.all { it.informationalLabel == null })

            val (json, jsonCount) =
                buildContactsExportPayload(
                    format = ContactsFileFormat.Json,
                    followHexes = listOf(carolHex, aliceHex),
                    ownAccountIdHex = ownHex,
                    encodeNpub = ops.encodeNpub,
                )
            assertEquals(2, jsonCount)
            val parsedJson =
                ContactsFileCodec.parse(json.toByteArray(StandardCharsets.UTF_8)) as ContactsFileParseResult.Parsed
            assertEquals(
                listOf(npubByHex.getValue(aliceHex), npubByHex.getValue(carolHex)),
                parsedJson.rows.map { it.rawKey },
            )
        }
}
