package dev.ipf.whitenoise.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

class ContactsFileCodecTest {
    @Test
    fun `csv export matches linux schema with empty private fields and round-trips`() {
        val npubA = "npub1" + "a".repeat(58)
        val npubB = "npub1" + "c".repeat(58)

        val csv = ContactsFileCodec.encodeCsv(listOf(npubA, npubB))
        assertEquals(
            "name,npub,nickname,blocked\n" +
                "\"\",\"$npubA\",\"\",false\n" +
                "\"\",\"$npubB\",\"\",false\n",
            csv,
        )

        val parsed = ContactsFileCodec.parse(csv.toByteArray(StandardCharsets.UTF_8)) as ContactsFileParseResult.Parsed
        assertEquals(ContactsFileFormat.Csv, parsed.format)
        assertEquals(listOf(npubA, npubB), parsed.rows.map { it.rawKey })
        assertTrue(parsed.rows.all { it.informationalName == null && it.informationalNickname == null })
        assertTrue(parsed.rows.all { it.informationalBlocked == false })
    }

    @Test
    fun `json export matches linux 2-space schema and round-trips`() {
        val npubA = "npub1" + "a".repeat(58)
        val npubB = "npub1" + "c".repeat(58)

        val json = ContactsFileCodec.encodeJson(listOf(npubA, npubB))
        assertEquals(
            """
            [
              {
                "name": "",
                "npub": "$npubA",
                "nickname": "",
                "blocked": false
              },
              {
                "name": "",
                "npub": "$npubB",
                "nickname": "",
                "blocked": false
              }
            ]
            """.trimIndent() + "\n",
            json,
        )

        val parsed = ContactsFileCodec.parse(json.toByteArray(StandardCharsets.UTF_8)) as ContactsFileParseResult.Parsed
        assertEquals(ContactsFileFormat.Json, parsed.format)
        assertEquals(listOf(npubA, npubB), parsed.rows.map { it.rawKey })
        assertTrue(parsed.rows.all { it.informationalName == null && it.informationalNickname == null })
        assertTrue(parsed.rows.all { it.informationalBlocked == false })
    }

    @Test
    fun `empty exports produce valid empty linux files`() {
        assertEquals("name,npub,nickname,blocked\n", ContactsFileCodec.encodeCsv(emptyList()))
        assertEquals("[]\n", ContactsFileCodec.encodeJson(emptyList()))

        val parsedCsv =
            ContactsFileCodec.parse("name,npub,nickname,blocked\n".toByteArray(StandardCharsets.UTF_8))
                as ContactsFileParseResult.Parsed
        assertTrue(parsedCsv.rows.isEmpty())

        val parsedJson =
            ContactsFileCodec.parse("[]\n".toByteArray(StandardCharsets.UTF_8)) as ContactsFileParseResult.Parsed
        assertTrue(parsedJson.rows.isEmpty())
    }

    @Test
    fun `reciprocal import parses linux csv export with quoted names commas and blocked flags`() {
        val npubAlice = "npub1" + "q".repeat(58)
        val npubBob = "npub1" + "p".repeat(58)
        val linuxCsv =
            "\uFEFFname,npub,nickname,blocked\r\n" +
                "\"Alice, \"\"The Cryptographer\"\"\",\"$npubAlice\",\"Work Alice\",false\r\n" +
                "\"Bob\",\"$npubBob\",\"Blocked Bob\",true\r\n" +
                "\"Broken\",\"not-a-key\",\"\",false\r\n"

        val parsed =
            ContactsFileCodec.parse(linuxCsv.toByteArray(StandardCharsets.UTF_8)) as ContactsFileParseResult.Parsed
        assertEquals(ContactsFileFormat.Csv, parsed.format)
        assertEquals(3, parsed.rows.size)
        assertEquals(npubAlice, parsed.rows[0].rawKey)
        assertEquals("Alice, \"The Cryptographer\"", parsed.rows[0].informationalName)
        assertEquals("Work Alice", parsed.rows[0].informationalNickname)
        assertEquals(false, parsed.rows[0].informationalBlocked)
        assertEquals(npubBob, parsed.rows[1].rawKey)
        assertEquals(true, parsed.rows[1].informationalBlocked)
        assertEquals("not-a-key", parsed.rows[2].rawKey)
    }

    @Test
    fun `reciprocal import parses linux json export and marks non-object rows invalid`() {
        val npubAlice = "npub1" + "q".repeat(58)
        val linuxJson =
            """
            [
              {
                "name": "Alice",
                "npub": "$npubAlice",
                "nickname": "Ally",
                "blocked": true
              },
              "stray-string",
              {
                "name": "Missing key"
              }
            ]
            """.trimIndent()

        val parsed =
            ContactsFileCodec.parse(linuxJson.toByteArray(StandardCharsets.UTF_8)) as ContactsFileParseResult.Parsed
        assertEquals(ContactsFileFormat.Json, parsed.format)
        assertEquals(3, parsed.rows.size)
        assertEquals(npubAlice, parsed.rows[0].rawKey)
        assertEquals("Alice", parsed.rows[0].informationalName)
        assertEquals("Ally", parsed.rows[0].informationalNickname)
        assertEquals(true, parsed.rows[0].informationalBlocked)
        assertNull(parsed.rows[1].rawKey)
        assertNull(parsed.rows[2].rawKey)
    }

    @Test
    fun `invalid malformed binary and deeply nested files are rejected`() {
        assertEquals(ContactsFileParseResult.InvalidFormat, ContactsFileCodec.parse(ByteArray(0)))
        assertEquals(ContactsFileParseResult.InvalidFormat, ContactsFileCodec.parse("   \n\t ".toByteArray()))
        assertEquals(
            ContactsFileParseResult.InvalidFormat,
            ContactsFileCodec.parse(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x01)),
        )
        assertEquals(ContactsFileParseResult.InvalidFormat, ContactsFileCodec.parse("{\"npub\":\"x\"}".toByteArray()))
        assertEquals(ContactsFileParseResult.InvalidFormat, ContactsFileCodec.parse("[] trailing".toByteArray()))
        assertEquals(
            ContactsFileParseResult.InvalidFormat,
            ContactsFileCodec.parse(("[".repeat(25) + "]".repeat(25)).toByteArray()),
        )
        val commentMaskedNesting = "[" + "/*]*/[".repeat(5_000) + "0" + "]".repeat(5_001)
        assertEquals(
            ContactsFileParseResult.InvalidFormat,
            ContactsFileCodec.parse(commentMaskedNesting.toByteArray(StandardCharsets.UTF_8)),
        )
        assertEquals(
            ContactsFileParseResult.InvalidFormat,
            ContactsFileCodec.parse("[// comment\n]".toByteArray(StandardCharsets.UTF_8)),
        )
        assertEquals(
            ContactsFileParseResult.InvalidFormat,
            ContactsFileCodec.parse("[{'npub':'npub1aaa'}]".toByteArray(StandardCharsets.UTF_8)),
        )
        assertEquals(
            ContactsFileParseResult.InvalidFormat,
            ContactsFileCodec.parse("name,email\nAlice,alice@example.com\n".toByteArray()),
        )
        assertEquals(
            ContactsFileParseResult.InvalidFormat,
            ContactsFileCodec.parse("name,npub\n\"unterminated,npub1aaa\n".toByteArray()),
        )
    }

    @Test
    fun `oversized files and row counts are rejected cleanly`() {
        val overByteLimit = "name,npub\n".toByteArray() + ByteArray(200) { 'a'.code.toByte() }
        assertEquals(
            ContactsFileParseResult.FileTooLarge,
            ContactsFileCodec.parse(overByteLimit, maxBytes = 100),
        )
        assertNull(ContactsFileCodec.readBoundedBytes(ByteArrayInputStream(overByteLimit), maxBytes = 100))

        val manyCsvRows =
            buildString {
                append("name,npub,nickname,blocked\n")
                repeat(12) { append("\"\",\"npub1${"a".repeat(58)}\",\"\",false\n") }
            }
        assertEquals(
            ContactsFileParseResult.FileTooLarge,
            ContactsFileCodec.parse(manyCsvRows.toByteArray(StandardCharsets.UTF_8), maxRows = 10),
        )

        val manyJsonRows =
            "[" + List(12) { """{"npub":"npub1${"a".repeat(58)}"}""" }.joinToString(",") + "]"
        assertEquals(
            ContactsFileParseResult.FileTooLarge,
            ContactsFileCodec.parse(manyJsonRows.toByteArray(StandardCharsets.UTF_8), maxRows = 10),
        )
        assertFalse(ContactsFileCodec.encodeCsv(listOf("npub1test")).contains("secret"))
    }
}
