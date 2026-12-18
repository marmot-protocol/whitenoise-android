package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ImpersonationDetectorNip05AndScriptTest {
    private val aliceHex = "11".repeat(32)
    private val bobHex = "22".repeat(32)
    private val carolHex = "33".repeat(32)
    private val attackerHex = "aa".repeat(32)

    @Test
    fun nip05DomainTyposquattingAndPunycodeTriggerCaution() {
        val trusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = carolHex,
                    labels = listOf("Carol"),
                    nip05Domain = "bitcoin.org",
                    priority = ImpersonationDetector.PRIORITY_FOLLOW,
                ),
            )
        // Typosquatting: bitco1n.org vs bitcoin.org
        val typoMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Unrelated"), nip05 = "someone@bitco1n.org"),
                trustedContacts = trusted,
                trustedAccountIds = setOf(carolHex),
            )
        assertEquals(LookalikeSeverity.Caution, typoMatch?.severity)
        assertEquals(LookalikeReason.Nip05DomainLookalike, typoMatch?.reason)
        assertEquals("bitcoin.org", typoMatch?.matchedDisplayLabel)

        // Punycode: xn--bitcin-0va.org decodes to bitcoín.org -> skeleton bitcoin.org
        val punycodeMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Unrelated"), nip05 = "someone@xn--bitcin-0va.org"),
                trustedContacts = trusted,
                trustedAccountIds = setOf(carolHex),
            )
        assertEquals(LookalikeSeverity.Caution, punycodeMatch?.severity)
        assertEquals(LookalikeReason.Nip05DomainLookalike, punycodeMatch?.reason)
        assertEquals("bitcoin.org", punycodeMatch?.matchedDisplayLabel)

        // Exact same NIP-05 host with a different local part must NOT flag.
        assertNull(
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Unrelated"), nip05 = "other@bitcoin.org"),
                trustedContacts = trusted,
                trustedAccountIds = setOf(carolHex),
            ),
        )
    }

    @Test
    fun exactFullNip05AddressSpoofingFlagsWithMatchedAddress() {
        val dmTrusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = carolHex,
                    labels = listOf("Carol"),
                    nip05Domain = "bitcoin.org",
                    priority = ImpersonationDetector.PRIORITY_ACTIVE_DM,
                    nip05 = "carol@bitcoin.org",
                ),
            )
        val dmMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Unrelated"), nip05 = "carol@bitcoin.org"),
                trustedContacts = dmTrusted,
                trustedAccountIds = setOf(carolHex),
            )
        assertEquals(
            LookalikeMatch(
                matchedAccountIdHex = carolHex,
                matchedDisplayLabel = "carol@bitcoin.org",
                severity = LookalikeSeverity.High,
                reason = LookalikeReason.Nip05DomainLookalike,
            ),
            dmMatch,
        )

        val followTrusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = carolHex,
                    labels = listOf("Carol"),
                    nip05Domain = "bitcoin.org",
                    priority = ImpersonationDetector.PRIORITY_FOLLOW,
                    nip05 = "carol@bitcoin.org",
                ),
            )
        val followExactMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Unrelated"), nip05 = "carol@bitcoin.org"),
                trustedContacts = followTrusted,
                trustedAccountIds = setOf(carolHex),
            )
        assertEquals(LookalikeSeverity.Caution, followExactMatch?.severity)
        assertEquals(LookalikeReason.Nip05DomainLookalike, followExactMatch?.reason)
        assertEquals("carol@bitcoin.org", followExactMatch?.matchedDisplayLabel)

        val followTypoMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Unrelated"), nip05 = "other@bitco1n.org"),
                trustedContacts = followTrusted,
                trustedAccountIds = setOf(carolHex),
            )
        assertEquals(LookalikeSeverity.Caution, followTypoMatch?.severity)
        assertEquals("carol@bitcoin.org", followTypoMatch?.matchedDisplayLabel)
    }

    @Test
    fun canonicalRootNip05DuplicateAndSeparatorOnlyVariantsRankCorrectly() {
        val rootDmTrusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = carolHex,
                    labels = listOf("Carol"),
                    nip05Domain = "example.com",
                    priority = ImpersonationDetector.PRIORITY_ACTIVE_DM,
                    nip05 = "_@example.com",
                ),
            )
        val rootDmMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Unrelated"), nip05 = "_@example.com"),
                trustedContacts = rootDmTrusted,
                trustedAccountIds = setOf(carolHex),
            )
        assertEquals(LookalikeSeverity.High, rootDmMatch?.severity)
        assertEquals(LookalikeReason.Nip05DomainLookalike, rootDmMatch?.reason)
        assertEquals("_@example.com", rootDmMatch?.matchedDisplayLabel)

        val followTrusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = carolHex,
                    labels = listOf("Carol"),
                    nip05Domain = "example.com",
                    priority = ImpersonationDetector.PRIORITY_FOLLOW,
                    nip05 = "maryjane@example.com",
                ),
            )
        // Separator-only variant on a 1-hop follow must stay Caution (never outrank exact duplicate).
        val separatorMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Unrelated"), nip05 = "mary-jane@example.com"),
                trustedContacts = followTrusted,
                trustedAccountIds = setOf(carolHex),
            )
        assertEquals(LookalikeSeverity.Caution, separatorMatch?.severity)
        assertEquals("maryjane@example.com", separatorMatch?.matchedDisplayLabel)

        // Cyrillic confusable in local part still escalates to High.
        val confusableMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("Unrelated"), nip05 = "m\u0430ryjane@example.com"),
                trustedContacts = followTrusted,
                trustedAccountIds = setOf(carolHex),
            )
        assertEquals(LookalikeSeverity.High, confusableMatch?.severity)
        assertEquals("maryjane@example.com", confusableMatch?.matchedDisplayLabel)
    }

    @Test
    fun styledLabelMatchingOneOfTrustedContactsLabelsDoesNotEscalateToHomoglyph() {
        val mathBoldAlice = "\uD835\uDC00\uD835\uDC25\uD835\uDC22\uD835\uDC1C\uD835\uDC1E"
        val trusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = aliceHex,
                    labels = listOf(mathBoldAlice, "Alice"),
                    priority = ImpersonationDetector.PRIORITY_FOLLOW,
                ),
            )
        val match =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf(mathBoldAlice)),
                trustedContacts = trusted,
                trustedAccountIds = setOf(aliceHex),
            )
        assertEquals(LookalikeSeverity.Caution, match?.severity)
        assertEquals(LookalikeReason.ExactSkeleton, match?.reason)
    }

    @Test
    fun persianZwnjIndicZwjEmojiZwjAndCjkPunctuationAreNotHomoglyphs() {
        val legitimateNames =
            listOf(
                "می\u200Cخواهم", // Persian ZWNJ
                "क्\u200Dषत्रिय", // Devanagari conjunct ZWJ
                "Alice 👨\u200D👩\u200D👧", // Emoji ZWJ sequence
                "東京（公式）", // CJK full-width punctuation
                "Alice！", // Trailing full-width exclamation mark
            )
        for (name in legitimateNames) {
            val match =
                ImpersonationDetector.detect(
                    candidate = LookalikeCandidate(attackerHex, listOf(name)),
                    trustedContacts =
                        listOf(
                            TrustedContactReference(
                                accountIdHex = aliceHex,
                                labels = listOf(name),
                                priority = ImpersonationDetector.PRIORITY_FOLLOW,
                            ),
                        ),
                    trustedAccountIds = setOf(aliceHex),
                )
            assertEquals(name, LookalikeSeverity.Caution, match?.severity)
            assertEquals(name, LookalikeReason.ExactSkeleton, match?.reason)
        }
    }

    @Test
    fun distinctThaiAndIndicVowelOrToneMarksDoNotCollide() {
        val thaiTrusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = aliceHex,
                    labels = listOf("สมชาย"),
                    priority = ImpersonationDetector.PRIORITY_NICKNAME,
                ),
            )
        // "ส้มชาย" adds Thai tone mark U+0E49 (mai tho) and is a distinct name.
        assertNull(
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("ส้มชาย")),
                trustedContacts = thaiTrusted,
                trustedAccountIds = setOf(aliceHex),
            ),
        )

        val indicTrusted =
            listOf(
                TrustedContactReference(
                    accountIdHex = bobHex,
                    labels = listOf("कमल"),
                    priority = ImpersonationDetector.PRIORITY_NICKNAME,
                ),
            )
        // "किमल" and "कुमल" differ by Devanagari vowel signs and must stay distinct.
        for (distinctName in listOf("किमल", "कुमल")) {
            assertNull(
                distinctName,
                ImpersonationDetector.detect(
                    candidate = LookalikeCandidate(attackerHex, listOf(distinctName)),
                    trustedContacts = indicTrusted,
                    trustedAccountIds = setOf(bobHex),
                ),
            )
        }

        // Latin combining diacritics still fold to catch "A\u0301lice" vs "Alice".
        val latinDiacriticMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("A\u0301lice")),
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
        assertEquals(LookalikeReason.ExactSkeleton, latinDiacriticMatch?.reason)
    }

    /** Preserve distinctions between Arabic letters while folding optional vowel marks. */
    @Test
    fun arabicHamzaAndMaddaRemainDistinctAfterCanonicalDecomposition() {
        val trusted =
            TrustedContactReference(aliceHex, listOf("امل"), priority = ImpersonationDetector.PRIORITY_ACTIVE_DM)
        for (name in listOf("أمل", "إمل", "آمل", "ا\u0654مل", "ا\u065Fمل")) {
            assertNull(
                name,
                ImpersonationDetector.detect(
                    LookalikeCandidate(attackerHex, listOf(name)),
                    listOf(trusted),
                    setOf(aliceHex),
                ),
            )
        }
        assertEquals("ا", ImpersonationSkeleton.normalizeLabel("ا\u0652").skeleton)
        val short = LookalikeCandidate(attackerHex, listOf("ا\u0657مل"))
        val vowelMatch = ImpersonationDetector.detect(short, listOf(trusted), setOf(aliceHex))
        assertEquals(LookalikeReason.ExactSkeleton, vowelMatch?.reason)
        assertEquals(LookalikeSeverity.Caution, vowelMatch?.severity)
    }

    @Test
    fun arabicHarakatAndHebrewNiqqudFoldToExactSkeleton() {
        val arabicMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("م\u064Fحمد")),
                trustedContacts =
                    listOf(
                        TrustedContactReference(
                            accountIdHex = aliceHex,
                            labels = listOf("محمد"),
                            priority = ImpersonationDetector.PRIORITY_FOLLOW,
                        ),
                    ),
                trustedAccountIds = setOf(aliceHex),
            )
        assertEquals(LookalikeSeverity.Caution, arabicMatch?.severity)
        assertEquals(LookalikeReason.ExactSkeleton, arabicMatch?.reason)

        val hebrewMatch =
            ImpersonationDetector.detect(
                candidate = LookalikeCandidate(attackerHex, listOf("ש\u05B8\u05C1לו\u05B9ם")),
                trustedContacts =
                    listOf(
                        TrustedContactReference(
                            accountIdHex = bobHex,
                            labels = listOf("שלום"),
                            priority = ImpersonationDetector.PRIORITY_FOLLOW,
                        ),
                    ),
                trustedAccountIds = setOf(bobHex),
            )
        assertEquals(LookalikeSeverity.Caution, hebrewMatch?.severity)
        assertEquals(LookalikeReason.ExactSkeleton, hebrewMatch?.reason)
    }
}
