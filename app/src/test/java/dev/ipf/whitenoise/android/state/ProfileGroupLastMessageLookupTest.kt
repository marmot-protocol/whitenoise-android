package dev.ipf.whitenoise.android.state

import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.BlockedUserFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MediaAttachmentReferenceFfi
import dev.ipf.marmotkit.ProductRecordResultFfi
import dev.ipf.marmotkit.TimelineMessageQueryFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.marmotkit.TimelinePageFfi
import dev.ipf.marmotkit.TimelineReactionSummaryFfi
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.GROUP_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_ID
import dev.ipf.whitenoise.android.state.ConversationActionFixtures.TARGET_REF
import dev.ipf.whitenoise.android.state.ProfileGroupLastMessageResult.Exhausted
import dev.ipf.whitenoise.android.state.ProfileGroupLastMessageResult.Found
import dev.ipf.whitenoise.android.state.ProfileGroupLastMessageResult.Unavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The group-profile row reads one member's newest eligible local message (#4892). The scan is
 * bounded, narrowed natively to the account's group and sender, and every exclusion the transcript
 * already applies must also keep a row out of the profile.
 */
class ProfileGroupLastMessageLookupTest {
    /** The newest eligible row answers, and the native query carries only this group and sender. */
    @Test
    fun readsTheNewestEligibleRowWithANarrowedNativeQuery() =
        runTest {
            val queries = mutableListOf<TimelineMessageQueryFfi>()
            val result =
                readLatestGroupMemberMessage(
                    groupIdHex = GROUP_ID,
                    senderIdHex = SENDER,
                    hiddenIds = emptySet(),
                    nowMillis = NOW_MILLIS,
                    readPage = { query ->
                        queries += query
                        page(listOf(record("a1", 30uL, "newest")), hasMoreBefore = false)
                    },
                )

            assertEquals(Found("a1", 30uL, "newest", expiresAtMillis = null), result)
            val query = queries.single()
            assertEquals(GROUP_ID, query.groupIdHex)
            assertEquals(SENDER, query.sender)
            assertNull(query.search)
            assertNull(query.cursorGroupId)
            assertNull(query.before)
            assertNull(query.beforeMessageId)
            assertEquals(0u, query.attachmentType)
            assertEquals(50u, query.limit)
            assertTrue(query.searchWallClock)
        }

    /** Edits, reactions, membership events, deleted, invalidated, expired and hidden rows never answer. */
    @Test
    fun skipsRowsTheTranscriptWouldNotShowOrTheDeviceHid() =
        runTest {
            val rows =
                listOf(
                    record("answer", 20uL, "still here"),
                    record("hidden", 30uL),
                    record("expired", 40uL, expiresAt = 1uL),
                    record("invalidated", 50uL, invalidation = "forfeited"),
                    record("deleted", 60uL, deleted = true),
                    record("membership", 70uL, kind = 1210uL),
                    record("reaction", 80uL, kind = 7uL),
                    record("edit", 90uL, kind = 1009uL),
                )
            val result =
                readLatestGroupMemberMessage(
                    groupIdHex = GROUP_ID,
                    senderIdHex = SENDER,
                    hiddenIds = setOf("hidden"),
                    nowMillis = NOW_MILLIS,
                    readPage = { page(rows, hasMoreBefore = false) },
                )

            assertEquals(Found("answer", 20uL, "still here", expiresAtMillis = null), result)
        }

    /** A message with only an accepted attachment is a real post and answers with its label. */
    @Test
    fun anAttachmentOnlyMessageCanAnswer() =
        runTest {
            val row =
                record(
                    id = "file",
                    at = 5uL,
                    text = "",
                    media = listOf(MediaAttachmentOutcomeFfi.Accepted(0u, reference("photo.jpg", "image/jpeg"))),
                )
            val result =
                readLatestGroupMemberMessage(
                    groupIdHex = GROUP_ID,
                    senderIdHex = SENDER,
                    hiddenIds = emptySet(),
                    nowMillis = NOW_MILLIS,
                    readPage = { page(listOf(row), hasMoreBefore = false) },
                )

            assertEquals(Found("file", 5uL, "photo.jpg", expiresAtMillis = null), result)
        }

    /** A disappearing message carries its deadline so an open profile can stop offering it. */
    @Test
    fun aDisappearingMessageCarriesItsDeadline() =
        runTest {
            val result =
                readLatestGroupMemberMessage(
                    groupIdHex = GROUP_ID,
                    senderIdHex = SENDER,
                    hiddenIds = emptySet(),
                    nowMillis = NOW_MILLIS,
                    readPage = {
                        page(listOf(record("expiring", 5uL, expiresAt = 40uL)), hasMoreBefore = false)
                    },
                )

            assertEquals(Found("expiring", 5uL, "hello", expiresAtMillis = 40_000L), result)
        }

    /** Another member's text is never taken even when a native filter could not be applied. */
    @Test
    fun anotherSendersMessageNeverAnswers() =
        runTest {
            val result =
                readLatestGroupMemberMessage(
                    groupIdHex = GROUP_ID,
                    senderIdHex = SENDER,
                    hiddenIds = emptySet(),
                    nowMillis = NOW_MILLIS,
                    readPage = {
                        page(
                            listOf(record("other", 5uL, "not mine", sender = OTHER_SENDER)),
                            hasMoreBefore = false,
                        )
                    },
                )

            assertEquals(Exhausted, result)
        }

    /** A page arrives oldest first, so the row that answers is its newest eligible one. */
    @Test
    fun takesTheNewestEligibleRowFromAnOldestFirstPage() =
        runTest {
            val result =
                readLatestGroupMemberMessage(
                    groupIdHex = GROUP_ID,
                    senderIdHex = SENDER,
                    hiddenIds = emptySet(),
                    nowMillis = NOW_MILLIS,
                    readPage = {
                        page(
                            listOf(
                                record("ten", 10uL, "ten"),
                                record("eleven", 11uL, "eleven"),
                                record("twelve", 12uL, "twelve"),
                            ),
                            hasMoreBefore = false,
                        )
                    },
                )

            assertEquals(Found("twelve", 12uL, "twelve", expiresAtMillis = null), result)
        }

    /** Equal timestamps keep MDK's page order, so the later row on the page is the one shown. */
    @Test
    fun anEqualTimestampTieKeepsTheLaterPageRow() =
        runTest {
            val result =
                readLatestGroupMemberMessage(
                    groupIdHex = GROUP_ID,
                    senderIdHex = SENDER,
                    hiddenIds = emptySet(),
                    nowMillis = NOW_MILLIS,
                    readPage = {
                        page(
                            listOf(
                                record("first-at-same-second", 10uL, "first"),
                                record("second-at-same-second", 10uL, "second"),
                            ),
                            hasMoreBefore = false,
                        )
                    },
                )

            assertEquals(Found("second-at-same-second", 10uL, "second", expiresAtMillis = null), result)
        }

    /** The oldest row of a rejected page becomes the next cursor, so the scan moves to older history. */
    @Test
    fun continuesFromTheOldestRowOfTheRejectedPage() =
        runTest {
            var reads = 0
            val result =
                readLatestGroupMemberMessage(
                    groupIdHex = GROUP_ID,
                    senderIdHex = SENDER,
                    hiddenIds = emptySet(),
                    nowMillis = NOW_MILLIS,
                    readPage = { query ->
                        reads++
                        if (reads == 1) {
                            assertNull(query.cursorGroupId)
                            page(
                                listOf(
                                    record("edit-oldest", 20uL, kind = 1009uL),
                                    record("edit-newest", 30uL, kind = 1009uL),
                                ),
                                hasMoreBefore = true,
                            )
                        } else {
                            assertEquals(20uL, query.before)
                            assertEquals("edit-oldest", query.beforeMessageId)
                            assertEquals(GROUP_ID, query.cursorGroupId)
                            page(listOf(record("answer", 10uL)), hasMoreBefore = false)
                        }
                    },
                )

            assertEquals(Found("answer", 10uL, "hello", expiresAtMillis = null), result)
            assertEquals(2, reads)
        }

    /** Reaching the start of history with no eligible row is exhaustion, not a claim the member never posted. */
    @Test
    fun anEmptyEndOfHistoryIsExhaustion() =
        runTest {
            val result =
                readLatestGroupMemberMessage(
                    groupIdHex = GROUP_ID,
                    senderIdHex = SENDER,
                    hiddenIds = emptySet(),
                    nowMillis = NOW_MILLIS,
                    readPage = { page(emptyList(), hasMoreBefore = false) },
                )

            assertEquals(Exhausted, result)
        }

    /** When the four-page budget ends with history still below it, the answer is unavailable, not exhausted. */
    @Test
    fun thePageBudgetEndsAsUnavailable() =
        runTest {
            var reads = 0
            val result =
                readLatestGroupMemberMessage(
                    groupIdHex = GROUP_ID,
                    senderIdHex = SENDER,
                    hiddenIds = emptySet(),
                    nowMillis = NOW_MILLIS,
                    readPage = { query ->
                        reads++
                        if (reads == 1) {
                            assertNull(query.cursorGroupId)
                        } else {
                            // Each page's oldest row, the cursor, is its single row.
                            assertEquals((40L - (reads - 1)).toULong(), query.before)
                            assertEquals("edit-${reads - 1}", query.beforeMessageId)
                        }
                        page(listOf(record("edit-$reads", (40L - reads).toULong(), kind = 1009uL)), true)
                    },
                )

            assertEquals(Unavailable, result)
            assertEquals(4, reads)
        }

    /**
     * An empty page that still claims older history cannot be read as the end. The fake counts its
     * reads: [Unavailable] is also the scan's starting answer, so only a read proves the empty page
     * was actually examined instead of the scan answering before it looked.
     */
    @Test
    fun anEmptyPageWithMoreHistoryIsUnavailable() =
        runTest {
            var reads = 0
            val result =
                readLatestGroupMemberMessage(
                    groupIdHex = GROUP_ID,
                    senderIdHex = SENDER,
                    hiddenIds = emptySet(),
                    nowMillis = NOW_MILLIS,
                    readPage = {
                        reads++
                        page(emptyList(), hasMoreBefore = true)
                    },
                )

            assertEquals(Unavailable, result)
            assertEquals(1, reads)
        }

    /**
     * A native failure offers at most a retry; it never becomes exhausted history. The fake counts
     * its reads: [Unavailable] alone cannot tell "the failing read was caught" from "the scan
     * refused to read at all", and only the first proves the failure path ran.
     */
    @Test
    fun aNativeFailureIsUnavailable() =
        runTest {
            var reads = 0
            val result =
                readLatestGroupMemberMessage(
                    groupIdHex = GROUP_ID,
                    senderIdHex = SENDER,
                    hiddenIds = emptySet(),
                    nowMillis = NOW_MILLIS,
                    readPage = {
                        reads++
                        throw IllegalStateException("search unavailable")
                    },
                )

            assertEquals(Unavailable, result)
            assertEquals(1, reads)
        }

    /** Dismissal or an account change cancels the lookup through the caller's coroutine. */
    @Test
    fun cancellationIsNotSwallowed() =
        runTest {
            val thrown =
                runCatching {
                    readLatestGroupMemberMessage(
                        groupIdHex = GROUP_ID,
                        senderIdHex = SENDER,
                        hiddenIds = emptySet(),
                        nowMillis = NOW_MILLIS,
                        readPage = { throw CancellationException("dismissed") },
                    )
                }.exceptionOrNull()

            assertTrue(thrown is CancellationException)
        }

    /** One MDK page in the order MDK returns it: oldest row first. */
    private fun page(
        rows: List<TimelineMessageRecordFfi>,
        hasMoreBefore: Boolean,
    ) = TimelinePageFfi(messages = rows, hasMoreBefore = hasMoreBefore, hasMoreAfter = false)

    /** Builds a native timeline row with independently configurable eligibility and retention. */
    @Suppress("LongParameterList")
    private fun record(
        id: String,
        at: ULong,
        text: String = "hello",
        sender: String = SENDER,
        kind: ULong = 9uL,
        deleted: Boolean = false,
        invalidation: String? = null,
        expiresAt: ULong? = null,
        media: List<MediaAttachmentOutcomeFfi> = emptyList(),
    ) = StateRecords.timelineRecord(
        messageIdHex = id,
        groupIdHex = GROUP_ID,
        timelineAt = at,
        receivedAt = at,
        reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
        sender = sender,
        plaintext = text,
        kind = kind,
        deleted = deleted,
        invalidationStatus = invalidation,
        retentionSeconds = expiresAt?.let { 1uL },
        retentionExpiresAt = expiresAt,
        media = media,
    )

    /** Supplies attachment metadata for snippet tests without requesting any media. */
    private fun reference(
        fileName: String,
        mediaType: String,
    ) = MediaAttachmentReferenceFfi(
        locators = emptyList(),
        ciphertextSha256 = "11".repeat(32),
        plaintextSha256 = "22".repeat(32),
        nonceHex = "00".repeat(12),
        fileName = fileName,
        mediaType = mediaType,
        version = EncryptedMediaVersionFfi.V1,
        sourceEpoch = 1uL,
        dim = null,
        thumbhash = null,
    )

    private companion object {
        val SENDER = "ab".repeat(32)
        val OTHER_SENDER = "cd".repeat(32)
        const val NOW_MILLIS = 10_000L
    }
}

/** The host entry pins the account that owns the group and refuses an id MDK cannot filter. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ProfileGroupLastMessageHostTest {
    /** Captures the native query to check its account, group and sender before accepting the fixture answer. */
    @Test
    fun lookupUsesTheGroupsOwningAccountAndScopesTheNativeQuery() =
        runBlocking {
            val calls = mutableListOf<Pair<String, TimelineMessageQueryFfi>>()
            val state =
                ConversationActionFixtures.appState(
                    ConversationActionFixtures.native { name, args ->
                        when (name) {
                            "timelineMessages" -> {
                                calls += (args[0] as String) to (args[1] as TimelineMessageQueryFfi)
                                TimelinePageFfi(
                                    messages = listOf(answerRecord()),
                                    hasMoreBefore = false,
                                    hasMoreAfter = false,
                                )
                            }
                            "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                            else -> error("Unexpected native call: $name")
                        }
                    },
                )
            state.runtimeMirrors.blocks.install(blockList(), TARGET_REF)

            val result =
                state.findLatestGroupMemberMessage(
                    ProfileGroupContext(TARGET_REF, GROUP_ID, TARGET_ID),
                    nowMillis = 10_000L,
                )

            assertEquals(Found("answer", 7uL, "hello", expiresAtMillis = null), result)
            val (accountRef, query) = calls.single()
            assertEquals(TARGET_REF, accountRef)
            assertEquals(GROUP_ID, query.groupIdHex)
            assertEquals(TARGET_ID, query.sender)
        }

    /**
     * A member id MDK cannot narrow would force an unbounded scan, so the lookup answers unavailable
     * first. The fake records every native call: the lookup swallows exceptions into [Unavailable],
     * so a throwing fake alone cannot tell "the guard refused the read" from "the guard failed, the
     * read ran and the fake threw" — the recorded calls prove no read started.
     */
    @Test
    fun aMemberIdMdkCannotFilterStartsNoRead() =
        runBlocking {
            val nativeCalls = mutableListOf<String>()
            val state =
                ConversationActionFixtures.appState(
                    ConversationActionFixtures.native { name, _ ->
                        nativeCalls += name
                        error("No native read expected, but saw $name")
                    },
                )
            state.runtimeMirrors.blocks.install(blockList(), TARGET_REF)

            val result =
                state.findLatestGroupMemberMessage(
                    ProfileGroupContext(TARGET_REF, GROUP_ID, "not-canonical-hex"),
                )

            assertEquals(Unavailable, result)
            assertEquals(emptyList<String>(), nativeCalls)
        }

    /** Shared history stays after a block, but the profile neither reads nor shows the blocked member's message. */
    @Test
    fun anAlreadyBlockedMembersMessageIsNeverRead() =
        runBlocking {
            val nativeCalls = mutableListOf<String>()
            val state =
                ConversationActionFixtures.appState(
                    ConversationActionFixtures.native { name, _ ->
                        nativeCalls += name
                        error("No native read expected, but saw $name")
                    },
                )
            state.runtimeMirrors.blocks.install(blockList(TARGET_ID), TARGET_REF)
            val context = ProfileGroupContext(TARGET_REF, GROUP_ID, TARGET_ID)

            assertNull(state.loadedLatestGroupMemberMessage(context))
            assertEquals(Exhausted, state.findLatestGroupMemberMessage(context, nowMillis = 10_000L))
            assertEquals(emptyList<String>(), nativeCalls)
        }

    /** A block that lands while the history read is pending withholds the message that read returns. */
    @Test
    fun aBlockLandingDuringTheReadHidesItsAnswer() =
        runBlocking {
            lateinit var state: WhiteNoiseAppState
            var reads = 0
            state =
                ConversationActionFixtures.appState(
                    ConversationActionFixtures.native { name, _ ->
                        when (name) {
                            "timelineMessages" -> {
                                reads++
                                state.runtimeMirrors.blocks.install(blockList(TARGET_ID, revision = 2uL), TARGET_REF)
                                TimelinePageFfi(listOf(answerRecord()), hasMoreBefore = false, hasMoreAfter = false)
                            }
                            "recordHostTiming" -> ProductRecordResultFfi.IGNORED_DISABLED
                            else -> error("Unexpected native call: $name")
                        }
                    },
                )
            state.runtimeMirrors.blocks.install(blockList(), TARGET_REF)

            val result =
                state.findLatestGroupMemberMessage(
                    ProfileGroupContext(TARGET_REF, GROUP_ID, TARGET_ID),
                    nowMillis = 10_000L,
                )

            assertEquals(1, reads)
            assertEquals(Exhausted, result)
        }

    /** A published block list naming [blocked], or nobody. */
    private fun blockList(
        blocked: String? = null,
        revision: ULong = 1uL,
    ) = BlockListSnapshotFfi(
        revision,
        listOfNotNull(blocked?.let { BlockedUserFfi(it, isPrivate = false, createdAtMs = 1L) }),
    )

    /** Returns a row whose sender and group match the recorded native query. */
    private fun answerRecord(): TimelineMessageRecordFfi =
        StateRecords.timelineRecord(
            messageIdHex = "answer",
            groupIdHex = GROUP_ID,
            timelineAt = 7uL,
            receivedAt = 7uL,
            reactions = TimelineReactionSummaryFfi(byEmoji = emptyList(), userReactions = emptyList()),
            sender = TARGET_ID,
            plaintext = "hello",
        )
}
