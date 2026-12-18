package dev.ipf.whitenoise.android.ui.conversation.share

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.provider.ContactsContract
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.state.PendingAttachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** A received VCF must validate before only a user-triggered system intent can read it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReceivedContactIntentsTest {
    /** The own-client VCF parses; malformed, oversized and multi-contact payloads fail closed. */
    @Test fun validatesOneBoundedContact() {
        val contact = SharedContact("Ada Example", "+123456789", "ada@example.org")
        val valid = vcardFile(buildVCard(contact))
        assertEquals(contact, validatedReceivedVCard(valid))
        assertNull(validatedReceivedVCard(vcardFile("BEGIN:VCARD\nFN:Ada\nEND:VCARD")))
        assertNull(validatedReceivedVCard(vcardFile(buildVCard(contact) + buildVCard(contact))))
        assertNull(validatedReceivedVCard(vcardFile("x".repeat(1_048_577))))
        val invalidUtf8 =
            File.createTempFile("received-contact-invalid-", ".vcf").apply {
                writeBytes(byteArrayOf(-1, -2))
            }
        assertNull(validatedReceivedVCard(invalidUtf8))
    }

    /** Folded fields retain their continuation and escaped backslashes decode only once. */
    @Test fun unfoldsFieldsAndDecodesEscapesOnce() {
        val folded =
            vcardFile(
                listOf("BEGIN:VCARD", "VERSION:4.0", "FN:Ada ", " Example", "EMAIL:ada@", "\texample.org", "END:VCARD")
                    .joinToString("\r\n", postfix = "\r\n"),
            )
        assertEquals(SharedContact("Ada Example", null, "ada@example.org"), validatedReceivedVCard(folded))

        val escaped = vcardFile("BEGIN:VCARD\nVERSION:4.0\nFN:Backslash \\\\n and comma\\, here\nEND:VCARD\n")
        assertEquals("Backslash \\n and comma, here", validatedReceivedVCard(escaped)?.name)
    }

    /** Each field is capped on a code point boundary so a card cannot force an enormous layout. */
    @Test fun capsFieldsWithoutSplittingSurrogatePairs() {
        val emoji = "\uD83D\uDE00"
        val long = emoji.repeat(MAX_VCARD_FIELD_LENGTH + 50)
        val card = "BEGIN:VCARD\nVERSION:4.0\nFN:$long\nTEL:${"1".repeat(100_000)}\nEMAIL:a@b.c\nEND:VCARD\n"
        val contact = parseSingleVCard(card.toByteArray())!!
        assertEquals(emoji.repeat(MAX_VCARD_FIELD_LENGTH), contact.name)
        assertEquals(MAX_VCARD_FIELD_LENGTH, contact.phone!!.length)
        assertEquals("a@b.c", contact.email)
    }

    /** A capped name cannot prove a caption is generated, so text typed after a full-cap name stays visible. */
    @Test fun cappedContactNeverHidesCaptionText() {
        val longName = "N".repeat(MAX_VCARD_FIELD_LENGTH + 44)
        val card = "BEGIN:VCARD\nVERSION:4.0\nFN:$longName\nTEL:+123456\nEND:VCARD\n"
        val contact = parseSingleVCard(card.toByteArray())!!
        assertEquals(MAX_VCARD_FIELD_LENGTH, contact.name!!.length)
        val capName = longName.take(MAX_VCARD_FIELD_LENGTH)
        assertFalse(isContactShareCaption("$capName see you at noon\n+123456", contact))
        assertFalse(isContactShareCaption("$longName\n+123456", contact))
        assertTrue(isContactShareCaption("$capName\n+123456", contact))
    }

    /** Padding is trimmed before the cap, so a short value after long whitespace still validates. */
    @Test fun capsFieldsAfterTrimmingPadding() {
        val padding = " ".repeat(MAX_VCARD_FIELD_LENGTH * 2)
        val card = "BEGIN:VCARD\nVERSION:4.0\nFN:${padding}Alice\nEND:VCARD\n"
        assertEquals("Alice", parseSingleVCard(card.toByteArray())!!.name)
    }

    /** vCard fields strip bidi overrides, invisible format chars, tag chars, control chars, and combining floods. */
    @Test fun vCardParserStripsUnsafeBidiInvisibleAndControlCharacters() {
        val zalgo = "a" + "\u0301".repeat(16)
        val expectedZalgo = "a" + "\u0301".repeat(4)
        val card =
            listOf(
                "BEGIN:VCARD",
                "VERSION:4.0",
                "FN:Ada\u202E\u200B\u0007\uDB40\uDC01 $zalgo",
                "TEL:+1 555\u202E 0100\uFEFF",
                "EMAIL:ada\u200B@example.org\u00AD",
                "END:VCARD",
            ).joinToString("\n", postfix = "\n")
        val contact = parseSingleVCard(card.toByteArray())!!
        assertEquals("Ada $expectedZalgo", contact.name)
        assertEquals("+1 555 0100", contact.phone)
        assertEquals("ada@example.org", contact.email)

        val invisibleOnly = "BEGIN:VCARD\nVERSION:4.0\nFN:\u202E\u200B\u0007\nTEL:+123456\nEND:VCARD\n"
        assertNull(parseSingleVCard(invisibleOnly.toByteArray())!!.name)
    }

    /** View passes the exact content URI as data and ClipData with a temporary read grant. */
    @Test fun viewIntentGrantsOnlyReadAccess() {
        val uri = Uri.parse("content://test.example/contact.vcf")
        val intent = viewReceivedContactIntent(uri)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(VCARD_MIME_TYPE, intent.type)
        assertEquals(uri, intent.data)
        assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertFalse(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
    }

    /** A raw contacts-app VCF yields a caption that draws the same card as a picker share. */
    @Test fun rawVCardAttachmentRendersAsContactCard() {
        val export =
            listOf(
                "BEGIN:VCARD",
                "VERSION:2.1",
                "N:Example;Ada;;;",
                "FN:Ada Example",
                "TEL;CELL:+1 555 0100",
                "END:VCARD",
            ).joinToString("\r\n", postfix = "\r\n")
        val raw = PendingAttachment(export.toByteArray(), "text/x-vcard", "Ada Example.vcf")
        val contact = attachedVCardContact(raw)
        assertEquals(SharedContact("Ada Example", "+1 555 0100", null), contact)
        assertEquals(contact, parseSharedContactFromText(formatContactShareText(contact!!)))

        // Octet-stream providers still match by name; other files and name-only cards stay plain files.
        assertEquals(contact, attachedVCardContact(raw.copy(mediaType = "application/octet-stream")))
        assertNull(attachedVCardContact(raw.copy(mediaType = "text/plain", fileName = "notes.txt")))
        val nameOnly = "BEGIN:VCARD\nVERSION:3.0\nFN:Ada\nEND:VCARD\n".toByteArray()
        assertNull(attachedVCardContact(raw.copy(plaintextBytes = nameOnly)))

        // A caption that would parse back to other fields is never generated: the card would lie.
        val numberInName = "BEGIN:VCARD\nVERSION:3.0\nFN:Ada\\n+1 555 9999\nTEL:+1 555 0100\nEND:VCARD\n"
        assertNull(attachedVCardContact(raw.copy(plaintextBytes = numberInName.toByteArray())))
        val shortNumber = "BEGIN:VCARD\nVERSION:3.0\nFN:Emergency\nTEL:911\nEND:VCARD\n"
        assertNull(attachedVCardContact(raw.copy(plaintextBytes = shortNumber.toByteArray())))
    }

    /** Add gives the editor validated fields and the VCF read grant without writing Contacts directly. */
    @Test fun addIntentOpensSystemEditor() {
        val uri = Uri.parse("content://test.example/contact.vcf")
        val contact = SharedContact("Ada", "+123", "ada@example.org")
        val intent = addReceivedContactIntent(uri, contact)
        assertEquals(Intent.ACTION_INSERT, intent.action)
        assertEquals(ContactsContract.Contacts.CONTENT_TYPE, intent.type)
        assertEquals("Ada", intent.getStringExtra(ContactsContract.Intents.Insert.NAME))
        assertEquals("+123", intent.getStringExtra(ContactsContract.Intents.Insert.PHONE))
        assertEquals("ada@example.org", intent.getStringExtra(ContactsContract.Intents.Insert.EMAIL))
        assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertFalse(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0)
    }

    /** A missing contact handler leaves Save VCF available on the card. */
    @Test fun missingHandlerHasRecoverableResult() {
        val result = launchReceivedContactIntent(Intent(Intent.ACTION_VIEW)) { throw ActivityNotFoundException() }
        assertEquals(ContactLaunchResult.NoHandler, result)
    }

    /** Test file isolated to Robolectric's private cache. */
    private fun vcardFile(content: String): File {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return File.createTempFile("received-contact-", ".vcf", context.cacheDir).apply { writeText(content) }
    }
}
