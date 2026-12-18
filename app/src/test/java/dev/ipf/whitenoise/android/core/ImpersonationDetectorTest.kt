package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ImpersonationDetectorTest {
    private val aliceHex = "11".repeat(32)
    private val bobHex = "22".repeat(32)
    private val attackerHex = "aa".repeat(32)

    @Test
    fun exactSkeletonAgainstSavedNicknameIsHighSeverity() {
        val match =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Alice_Smith")),
                trustedContacts =
                    listOf(
                        TrustedContactReference(
                            accountIdHex = aliceHex,
                            labels = listOf("Alice Smith"),
                            priority = ImpersonationDetector.PRIORITY_NICKNAME,
                        ),
                    ),
                trustedAccountIds = setOf(aliceHex),
            )

        assertEquals(
            LookalikeMatch(
                matchedAccountIdHex = aliceHex,
                matchedDisplayLabel = "Alice Smith",
                severity = LookalikeSeverity.High,
                reason = LookalikeReason.ExactSkeleton,
            ),
            match,
        )
    }

    @Test
    fun exactSkeletonAgainstActiveDmIsHighSeverity() {
        val match =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("alice.smith")),
                trustedContacts =
                    listOf(
                        TrustedContactReference(
                            accountIdHex = aliceHex,
                            labels = listOf("Alice-Smith"),
                            priority = ImpersonationDetector.PRIORITY_ACTIVE_DM,
                        ),
                    ),
                trustedAccountIds = setOf(aliceHex),
            )

        assertEquals(LookalikeSeverity.High, match?.severity)
        assertEquals(LookalikeReason.ExactSkeleton, match?.reason)
    }

    /** A shared first name alone warrants a caution even when the reference is a close contact. */
    @Test
    fun sharedSingleNamesAreDismissibleEvenForNicknamesAndAcceptedPeers() {
        for (priority in listOf(ImpersonationDetector.PRIORITY_NICKNAME, ImpersonationDetector.PRIORITY_ACTIVE_DM)) {
            for (name in listOf("Alice", "María", "Анна", "محمد", "सीता", "𐐀𐐁𐐂")) {
                val reference = TrustedContactReference(aliceHex, listOf(name), priority = priority)
                val candidate = LookalikeCandidate(attackerHex, listOf(name))
                val match = ImpersonationDetector.detect(candidate, listOf(reference), setOf(aliceHex))
                assertEquals(name, LookalikeSeverity.Caution, match?.severity)
                assertEquals(name, LookalikeReason.ExactSkeleton, match?.reason)
                val dismissed = setOf(attackerHex to aliceHex)
                assertNull(ImpersonationDetector.detect(candidate, listOf(reference), setOf(aliceHex), dismissed))
            }
        }
    }

    /** A change in script can make the same pair suspicious again. */
    @Test
    fun dismissingACommonNicknameDoesNotSilenceASpoofAgainstIt() {
        val reference =
            TrustedContactReference(aliceHex, listOf("Alice"), priority = ImpersonationDetector.PRIORITY_NICKNAME)
        val match =
            ImpersonationDetector.detect(
                LookalikeCandidate(attackerHex, listOf("Alic\u0435")),
                listOf(reference),
                setOf(aliceHex),
                setOf(attackerHex to aliceHex),
            )
        assertEquals(LookalikeSeverity.High, match?.severity)
        assertEquals(LookalikeReason.Homoglyph, match?.reason)
    }

    @Test
    fun ordinaryExactMatchAgainstOneHopFollowIsCaution() {
        val match =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Alice")),
                trustedContacts =
                    listOf(
                        TrustedContactReference(
                            accountIdHex = aliceHex,
                            labels = listOf("Alice"),
                            priority = ImpersonationDetector.PRIORITY_FOLLOW,
                        ),
                    ),
                trustedAccountIds = setOf(aliceHex),
            )

        assertEquals(
            LookalikeMatch(
                matchedAccountIdHex = aliceHex,
                matchedDisplayLabel = "Alice",
                severity = LookalikeSeverity.Caution,
                reason = LookalikeReason.ExactSkeleton,
            ),
            match,
        )
    }

    @Test
    fun cyrillicHomoglyphAgainstFollowElevatesToHighSeverity() {
        // Cyrillic 'А' (U+0410), 'і' (U+0456), 'с' (U+0441), 'е' (U+0435)
        val spoofed = "\u0410l\u0456\u0441\u0435"
        val match =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf(spoofed)),
                trustedContacts =
                    listOf(
                        TrustedContactReference(
                            accountIdHex = aliceHex,
                            labels = listOf("Alice"),
                            priority = ImpersonationDetector.PRIORITY_FOLLOW,
                        ),
                    ),
                trustedAccountIds = setOf(aliceHex),
            )

        assertEquals(
            LookalikeMatch(
                matchedAccountIdHex = aliceHex,
                matchedDisplayLabel = "Alice",
                severity = LookalikeSeverity.High,
                reason = LookalikeReason.Homoglyph,
            ),
            match,
        )
    }

    @Test
    fun greekAndFullwidthAndMathHomoglyphsTriggerHighHomoglyph() {
        val trusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = aliceHex,
                    labels = listOf("Alice"),
                    priority = ImpersonationDetector.PRIORITY_FOLLOW,
                ),
            )
        // Greek uppercase Alpha + Latin "lice"
        val greekMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("\u0391lice")),
                trustedContacts = trusted,
                trustedAccountIds = setOf(aliceHex),
            )
        // Fullwidth "Ａｌｉｃｅ"
        val fullwidthMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("\uFF21\uFF4C\uFF49\uFF43\uFF45")),
                trustedContacts = trusted,
                trustedAccountIds = setOf(aliceHex),
            )
        // Mathematical Bold "𝐀𝐥𝐢𝐜𝐞"
        val mathBoldAlice = "\uD835\uDC00\uD835\uDC25\uD835\uDC22\uD835\uDC1C\uD835\uDC1E"
        val mathBoldMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf(mathBoldAlice)),
                trustedContacts = trusted,
                trustedAccountIds = setOf(aliceHex),
            )

        for (match in listOf(greekMatch, fullwidthMatch, mathBoldMatch)) {
            assertNotNull(match)
            assertEquals(LookalikeSeverity.High, match?.severity)
            assertEquals(LookalikeReason.Homoglyph, match?.reason)
        }
    }

    @Test
    fun bidiOverrideZwjZwnjAndSoftHyphenSpoofingTriggersHighHomoglyph() {
        val trusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = aliceHex,
                    labels = listOf("Alice"),
                    priority = ImpersonationDetector.PRIORITY_FOLLOW,
                ),
            )
        val spoofedVariants =
            listOf(
                "\u202EAlice", // BiDi RLO override
                "Al\u200Dice", // ZWJ
                "Al\u200Cice", // ZWNJ
                "Al\u00ADice", // soft hyphen
            )
        for (variant in spoofedVariants) {
            val match =
                ImpersonationDetector.detect(
                    candidate = LookalikeCandidate(attackerHex, listOf(variant)),
                    trustedContacts = trusted,
                    trustedAccountIds = setOf(aliceHex),
                )
            assertEquals(variant, LookalikeSeverity.High, match?.severity)
            assertEquals(variant, LookalikeReason.Homoglyph, match?.reason)
        }
    }

    @Test
    fun legitimateIdenticalCyrillicNameIsNotFlaggedAsHomoglyph() {
        val match =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Анна")),
                trustedContacts =
                    listOf(
                        TrustedContactReference(
                            accountIdHex = aliceHex,
                            labels = listOf("Анна"),
                            priority = ImpersonationDetector.PRIORITY_FOLLOW,
                        ),
                    ),
                trustedAccountIds = setOf(aliceHex),
            )

        assertEquals(LookalikeSeverity.Caution, match?.severity)
        assertEquals(LookalikeReason.ExactSkeleton, match?.reason)
    }

    @Test
    fun nearMatchDistanceOneForDistinctiveHandlesIsCaution() {
        val trusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = bobHex,
                    labels = listOf("satoshi"),
                    priority = ImpersonationDetector.PRIORITY_NICKNAME,
                ),
            )
        val nearVariants = listOf("satohsi", "satosh1", "satoshii", "satosh")
        for (variant in nearVariants) {
            val match =
                ImpersonationDetector.detect(
                    candidate = LookalikeCandidate(attackerHex, listOf(variant)),
                    trustedContacts = trusted,
                    trustedAccountIds = setOf(bobHex),
                )
            assertEquals(variant, LookalikeSeverity.Caution, match?.severity)
            assertEquals(variant, LookalikeReason.NearMatch, match?.reason)
        }
    }

    @Test
    fun nearMatchDoesNotFireForShortHandlesOrDistanceTwo() {
        val trusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = bobHex,
                    labels = listOf("alice", "satoshi"),
                    priority = ImpersonationDetector.PRIORITY_NICKNAME,
                ),
            )
        // "alice" has length 5 (< 6), so distance-1 "alico" must not trigger NearMatch.
        assertNull(
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("alico")),
                trustedContacts = trusted,
                trustedAccountIds = setOf(bobHex),
            ),
        )
        // Distance 2 from "satoshi" must not trigger.
        assertNull(
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("satosxx")),
                trustedContacts = trusted,
                trustedAccountIds = setOf(bobHex),
            ),
        )
    }

    /** An earlier dismissal applies only at caution level. */
    @Test
    fun cautionDismissalDoesNotSuppressLaterHighSeverityEscalation() {
        val followAlice =
            listOf(
                TrustedContactReference(
                    accountIdHex = aliceHex,
                    labels = listOf("Alice"),
                    priority = ImpersonationDetector.PRIORITY_FOLLOW,
                ),
            )
        val dismissed = setOf(attackerHex to aliceHex)

        // Ordinary 1-hop follow match (Caution) stays suppressed after dismissal.
        assertNull(
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Alice")),
                trustedContacts = followAlice,
                trustedAccountIds = setOf(aliceHex),
                dismissedPairs = dismissed,
            ),
        )

        // Escalation to Cyrillic homoglyph (High) is NEVER suppressed by an earlier Caution dismissal.
        val homoglyphEscalation =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("\u0410l\u0456\u0441\u0435")),
                trustedContacts = followAlice,
                trustedAccountIds = setOf(aliceHex),
                dismissedPairs = dismissed,
            )
        assertEquals(LookalikeSeverity.High, homoglyphEscalation?.severity)
        assertEquals(LookalikeReason.Homoglyph, homoglyphEscalation?.reason)

        // A later exact match against a distinctive saved nickname is also NOT suppressed.
        val nicknameAlice =
            listOf(
                TrustedContactReference(
                    accountIdHex = aliceHex,
                    labels = listOf("Alice Smith"),
                    priority = ImpersonationDetector.PRIORITY_NICKNAME,
                ),
            )
        val nicknameEscalation =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Alice Smith")),
                trustedContacts = nicknameAlice,
                trustedAccountIds = setOf(aliceHex),
                dismissedPairs = dismissed,
            )
        assertEquals(LookalikeSeverity.High, nicknameEscalation?.severity)
        assertEquals(LookalikeReason.ExactSkeleton, nicknameEscalation?.reason)
    }

    @Test
    fun samePubkeyOrTrustedAccountIsNoOp() {
        val trusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = aliceHex,
                    labels = listOf("Alice"),
                    priority = ImpersonationDetector.PRIORITY_NICKNAME,
                ),
            )
        // Same key (even uppercase hex)
        assertNull(
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(aliceHex.uppercase(), listOf("Alice")),
                trustedContacts = trusted,
                trustedAccountIds = setOf(aliceHex),
            ),
        )
        // Different key already trusted (e.g., followed or active DM)
        assertNull(
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(bobHex, listOf("Alice")),
                trustedContacts = trusted,
                trustedAccountIds = setOf(aliceHex, bobHex),
            ),
        )
    }

    @Test
    fun dismissedPairSuppressesOnlyThatMatchedContact() {
        val trusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = aliceHex,
                    labels = listOf("Alice"),
                    priority = ImpersonationDetector.PRIORITY_FOLLOW,
                ),
                TrustedContactReference(
                    accountIdHex = bobHex,
                    labels = listOf("Robert"),
                    priority = ImpersonationDetector.PRIORITY_FOLLOW,
                ),
            )
        // Dismissed against Alice -> no match for Alice
        assertNull(
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Alice")),
                trustedContacts = trusted,
                trustedAccountIds = setOf(aliceHex, bobHex),
                dismissedPairs = setOf(attackerHex to aliceHex),
            ),
        )
        // Same candidate mimicking Bob is still caught
        val bobMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Robert")),
                trustedContacts = trusted,
                trustedAccountIds = setOf(aliceHex, bobHex),
                dismissedPairs = setOf(attackerHex to aliceHex),
            )
        assertEquals(bobHex, bobMatch?.matchedAccountIdHex)
    }

    @Test
    fun shortNameGuardPreventsFalsePositives() {
        val trusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = aliceHex,
                    labels = listOf("Al", "Bo", "X"),
                    priority = ImpersonationDetector.PRIORITY_NICKNAME,
                ),
            )
        for (shortName in listOf("Al", "Bo", "X", "A_l")) {
            assertNull(
                shortName,
                ImpersonationDetector.detect(
                    candidate = LookalikeCandidate(attackerHex, listOf(shortName)),
                    trustedContacts = trusted,
                    trustedAccountIds = setOf(aliceHex),
                ),
            )
        }
    }

    /** Resolve a shared compound name to the saved nickname ahead of a follow. */
    @Test
    fun ranksHighSeverityAndHigherTrustPriorityFirst() {
        val match =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Alice Smith")),
                trustedContacts =
                    listOf(
                        TrustedContactReference(
                            accountIdHex = bobHex,
                            labels = listOf("Alice Smith"),
                            priority = ImpersonationDetector.PRIORITY_FOLLOW,
                        ),
                        TrustedContactReference(
                            accountIdHex = aliceHex,
                            labels = listOf("Alice Smith"),
                            priority = ImpersonationDetector.PRIORITY_NICKNAME,
                        ),
                    ),
                trustedAccountIds = setOf(aliceHex, bobHex),
            )

        assertEquals(aliceHex, match?.matchedAccountIdHex)
        assertEquals(LookalikeSeverity.High, match?.severity)
    }
}
