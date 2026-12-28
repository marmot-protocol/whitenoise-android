package dev.ipf.whitenoise.android.media

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Test-only offline fixture helper for rewriting a closed synthetic `session.sqlite` database so an uploaded,
 * retained attachment's stored `imeta` descriptor loses its remote locator while keeping its real MDK retention
 * record intact.
 *
 * Only fixture preparation touches the closed synthetic database (mirroring
 * `StartupSelfProfilePresentationFfiIntegrationTest` on `shared.sqlite3`); production code always reads exclusively
 * through MarmotKit.
 */
internal object RetainedSessionSqlCipherFixture {
    private const val PAGE_SIZE = 4_096
    private const val SALT_SIZE = 16
    private const val IV_SIZE = 16
    private const val HMAC_SIZE = 64
    private const val RESERVE_SIZE = IV_SIZE + HMAC_SIZE
    private const val IV_OFFSET = PAGE_SIZE - RESERVE_SIZE
    private const val HMAC_OFFSET = PAGE_SIZE - HMAC_SIZE
    private const val SQLITE_HEADER_MAGIC = "SQLite format 3\u0000"
    private const val SQLCIPHER_HMAC_SALT_MASK = 0x3a
    private const val HKDF_KEY_PREFIX = "marmot-app-sqlcipher-key"
    private const val HKDF_SESSION_LABEL = "marmot-app/session-sqlcipher-key/v2"
    private const val RAW_KEY_BYTES = 32
    private const val RESERVE_BYTE_OFFSET = 20
    private const val AGGREGATE_ORDER_BY_TARGET =
        "json_group_array(json(tag.value) ORDER BY CAST(tag.key AS INTEGER))"
    private const val AGGREGATE_ORDER_BY_MASKED =
        "json_group_array(json(tag.value)                                  )"
    private val JSON_EACH_TIMELINE_TRIGGERS =
        listOf("attachment_source_update", "attachment_acquisition_source_UPDATE")

    /**
     * Strips all remote `locator`/`url` fields from [messageIdHex]'s `imeta` tag inside the closed synthetic
     * `session.sqlite` for ([accountLabel], [accountIdHex]), preserving MDK's retained attachment record and
     * verifying trigger consistency before re-encrypting the SQLCipher 4 database.
     */
    @Suppress("LongParameterList")
    fun stripMessageLocators(
        root: File,
        accountLabel: String,
        accountIdHex: String,
        secretKeyHex: String,
        groupIdHex: String,
        messageIdHex: String,
    ) {
        val accountDir = File(File(root, "accounts"), accountLabel)
        val dbFile = File(accountDir, "session.sqlite")
        val saltFile = File(accountDir, "session.sqlite.salt")
        val sourceWal = File(accountDir, "${dbFile.name}-wal")
        check(dbFile.isFile && saltFile.isFile) { "Closed fixture session.sqlite or salt missing in $accountDir" }
        check(!sourceWal.exists() || sourceWal.length() == 0L) {
            "Closed fixture has uncheckpointed WAL (${sourceWal.length()} bytes): $sourceWal"
        }
        val encKey = deriveSessionKey(accountLabel, accountIdHex, secretKeyHex, saltFile.readText().trim())
        val plainFile = File(accountDir, "session-plain-fixture.sqlite")
        try {
            val headerSalt = decryptSqlCipher4(dbFile, plainFile, encKey)
            withAggregateOrderByMasked(plainFile) {
                stripLocatorsInPlaintext(plainFile, groupIdHex, messageIdHex)
            }
            encryptSqlCipher4(plainFile, dbFile, encKey, headerSalt)
            cleanupSidecars(dbFile)
        } finally {
            cleanupSidecars(plainFile)
            plainFile.delete()
        }
    }

    /** Derives MDK's 32-byte raw SQLCipher v2 key (`HKDF-SHA256`) for `SqlcipherDatabaseKind::Session`. */
    private fun deriveSessionKey(
        label: String,
        accountIdHex: String,
        secretKeyHex: String,
        saltHex: String,
    ): ByteArray {
        val salt = hexDecode(saltHex)
        val secret = hexDecode(secretKeyHex)
        val pubkey = hexDecode(accountIdHex)
        val info =
            ByteArrayOutputStream()
                .apply {
                    writeHkdfPart(HKDF_KEY_PREFIX.toByteArray(Charsets.UTF_8))
                    writeHkdfPart(HKDF_SESSION_LABEL.toByteArray(Charsets.UTF_8))
                    writeHkdfPart(label.toByteArray(Charsets.UTF_8))
                    writeHkdfPart(pubkey)
                }.toByteArray()
        val prk = hmacSha256(salt, secret)
        return hmacSha256(prk, info + byteArrayOf(1))
    }

    /** Decrypts a SQLCipher 4 raw-key database page by page after verifying every page's HMAC-SHA512 tag. */
    private fun decryptSqlCipher4(
        encryptedFile: File,
        plainFile: File,
        encKey: ByteArray,
    ): ByteArray {
        val encrypted = encryptedFile.readBytes()
        check(encrypted.size >= PAGE_SIZE && encrypted.size % PAGE_SIZE == 0) {
            "Unexpected SQLCipher database length ${encrypted.size}"
        }
        val headerSalt = encrypted.copyOfRange(0, SALT_SIZE)
        val hmacKey = deriveSqlCipher4HmacKey(encKey, headerSalt)
        val pageCount = encrypted.size / PAGE_SIZE
        val plain = ByteArray(encrypted.size)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        val aesKey = SecretKeySpec(encKey, "AES")
        val sqliteMagic = SQLITE_HEADER_MAGIC.toByteArray(Charsets.US_ASCII)

        for (pageNumber in 1..pageCount) {
            val base = (pageNumber - 1) * PAGE_SIZE
            val dataStart = if (pageNumber == 1) SALT_SIZE else 0
            val expectedMac = encrypted.copyOfRange(base + HMAC_OFFSET, base + PAGE_SIZE)
            val actualMac = pageHmacSha512(hmacKey, encrypted, base + dataStart, HMAC_OFFSET - dataStart, pageNumber)
            check(MessageDigest.isEqual(expectedMac, actualMac)) {
                "SQLCipher HMAC mismatch on page $pageNumber"
            }
            val iv = encrypted.copyOfRange(base + IV_OFFSET, base + HMAC_OFFSET)
            cipher.init(Cipher.DECRYPT_MODE, aesKey, IvParameterSpec(iv))
            val decrypted = cipher.doFinal(encrypted, base + dataStart, IV_OFFSET - dataStart)
            if (pageNumber == 1) {
                sqliteMagic.copyInto(plain, destinationOffset = 0)
            }
            decrypted.copyInto(plain, destinationOffset = base + dataStart)
        }
        check(plain[RESERVE_BYTE_OFFSET].toInt() and 0xff == RESERVE_SIZE) {
            "Expected SQLCipher reserve size $RESERVE_SIZE, got ${plain[RESERVE_BYTE_OFFSET].toInt() and 0xff}"
        }
        plainFile.writeBytes(plain)
        return headerSalt
    }

    /** Re-encrypts a closed plaintext SQLite file (with 80-byte page reserve) back to SQLCipher 4 raw-key format. */
    private fun encryptSqlCipher4(
        plainFile: File,
        encryptedFile: File,
        encKey: ByteArray,
        headerSalt: ByteArray,
    ) {
        val plain = plainFile.readBytes()
        check(plain.size >= PAGE_SIZE && plain.size % PAGE_SIZE == 0) {
            "Unexpected plaintext SQLite length ${plain.size}"
        }
        check(plain[RESERVE_BYTE_OFFSET].toInt() and 0xff == RESERVE_SIZE) {
            "Plaintext SQLite lost SQLCipher reserve size $RESERVE_SIZE"
        }
        val hmacKey = deriveSqlCipher4HmacKey(encKey, headerSalt)
        val pageCount = plain.size / PAGE_SIZE
        val out = ByteArray(plain.size)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        val aesKey = SecretKeySpec(encKey, "AES")
        val random = SecureRandom()
        val iv = ByteArray(IV_SIZE)

        for (pageNumber in 1..pageCount) {
            val base = (pageNumber - 1) * PAGE_SIZE
            val dataStart = if (pageNumber == 1) SALT_SIZE else 0
            if (pageNumber == 1) {
                headerSalt.copyInto(out, destinationOffset = 0)
            }
            random.nextBytes(iv)
            cipher.init(Cipher.ENCRYPT_MODE, aesKey, IvParameterSpec(iv))
            val ciphertext = cipher.doFinal(plain, base + dataStart, IV_OFFSET - dataStart)
            ciphertext.copyInto(out, destinationOffset = base + dataStart)
            iv.copyInto(out, destinationOffset = base + IV_OFFSET)
            val mac = pageHmacSha512(hmacKey, out, base + dataStart, HMAC_OFFSET - dataStart, pageNumber)
            mac.copyInto(out, destinationOffset = base + HMAC_OFFSET)
        }
        val tmp = File(encryptedFile.parentFile, "${encryptedFile.name}.tmp")
        try {
            tmp.writeBytes(out)
            check(tmp.renameTo(encryptedFile)) { "Failed to replace encrypted fixture database $encryptedFile" }
        } finally {
            if (tmp.exists()) {
                tmp.delete()
            }
        }
    }

    /**
     * Temporarily masks SQLite 3.44+ aggregate `ORDER BY` syntax in `reaction_attachment_history_source` with
     * equal-length ASCII spaces so platform SQLite on API 34 (SQLite 3.39/3.42) can execute MDK's DML and triggers,
     * then restores the exact schema bytes before re-encryption.
     */
    private fun withAggregateOrderByMasked(
        plainFile: File,
        block: () -> Unit,
    ) {
        val target = AGGREGATE_ORDER_BY_TARGET.toByteArray(Charsets.UTF_8)
        val masked = AGGREGATE_ORDER_BY_MASKED.toByteArray(Charsets.UTF_8)
        check(target.size == masked.size) { "Aggregate ORDER BY mask must preserve byte length" }
        val original = plainFile.readBytes()
        val offset = findSingleBytePatternOffset(original, target)
        masked.copyInto(original, destinationOffset = offset)
        plainFile.writeBytes(original)
        block()
        val updated = plainFile.readBytes()
        val restoredOffset = findSingleBytePatternOffset(updated, masked)
        target.copyInto(updated, destinationOffset = restoredOffset)
        plainFile.writeBytes(updated)
    }

    /** Returns the unique byte offset of [pattern] in [data], failing if missing or ambiguous. */
    private fun findSingleBytePatternOffset(
        data: ByteArray,
        pattern: ByteArray,
    ): Int {
        var found = -1
        for (i in 0..(data.size - pattern.size)) {
            if (matchesAt(data, i, pattern)) {
                check(found < 0) { "Found multiple schema occurrences of aggregate ORDER BY clause" }
                found = i
            }
        }
        check(found >= 0) { "Expected MDK reaction_attachment_history_source aggregate ORDER BY clause in schema" }
        return found
    }

    /** Returns true when [data] contains [pattern] starting at [offset]. */
    private fun matchesAt(
        data: ByteArray,
        offset: Int,
        pattern: ByteArray,
    ): Boolean {
        if (offset < 0 || offset + pattern.size > data.size) return false
        for (i in pattern.indices) {
            if (data[offset + i] != pattern[i]) return false
        }
        return true
    }

    /** Strips locator entries across MDK's message/attachment tables and verifies retained slot consistency. */
    private fun stripLocatorsInPlaintext(
        plainFile: File,
        groupIdHex: String,
        messageIdHex: String,
    ) {
        val flags = SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        SQLiteDatabase.openDatabase(plainFile.absolutePath, null, flags).use { db ->
            db.beginTransaction()
            try {
                val originalSlot = readOriginalSlotJson(db, groupIdHex, messageIdHex)
                val strippedArray = stripLocatorFields(originalSlot)
                val strippedSlotJson = strippedArray.toString()
                val strippedTagsJson = JSONArray().put(strippedArray).toString()
                val strippedMediaJson = JSONObject().put("imeta", JSONArray().put(strippedArray)).toString()
                val where = "group_id_hex = ? AND message_id_hex = ?"
                val args = arrayOf(groupIdHex, messageIdHex)
                check(
                    db.update(
                        "attachment_acquisition",
                        ContentValues().apply { put("slot_json", strippedSlotJson) },
                        where,
                        args,
                    ) == 1,
                ) { "Expected one attachment_acquisition row for $messageIdHex" }
                check(
                    db.update(
                        "app_events",
                        ContentValues().apply { put("tags_json", strippedTagsJson) },
                        where,
                        args,
                    ) == 1,
                ) { "Expected one app_events row for $messageIdHex" }
                updateMessageTimelineAndHistory(
                    db = db,
                    where = where,
                    args = args,
                    strippedSlotJson = strippedSlotJson,
                    strippedTagsJson = strippedTagsJson,
                    strippedMediaJson = strippedMediaJson,
                )
                db.update(
                    "chat_list_rows",
                    ContentValues().apply {
                        put("last_message_tags_json", strippedTagsJson)
                        put("last_message_media_json", strippedMediaJson)
                    },
                    "group_id_hex = ?",
                    arrayOf(groupIdHex),
                )
                verifyStrippedSlotConsistency(db, groupIdHex, messageIdHex, strippedSlotJson)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { cursor ->
                check(cursor.moveToFirst() && cursor.getInt(0) == 0) {
                    "Plaintext SQLite WAL checkpoint did not complete cleanly"
                }
            }
        }
    }

    /**
     * Updates `message_timeline` and keeps `attachment_history.slot_json` synchronized. On SQLite 3.38+ (API 34+),
     * MDK's own triggers run natively; on older platform SQLite without JSON1 (`json_each`), the two JSON1 triggers
     * are temporarily dropped and restored verbatim within the transaction while updating `attachment_history`
     * directly.
     */
    @Suppress("LongParameterList")
    private fun updateMessageTimelineAndHistory(
        db: SQLiteDatabase,
        where: String,
        args: Array<String>,
        strippedSlotJson: String,
        strippedTagsJson: String,
        strippedMediaJson: String,
    ) {
        val timelineValues =
            ContentValues().apply {
                put("tags_json", strippedTagsJson)
                put("media_json", strippedMediaJson)
            }
        if (hasJsonEach(db)) {
            check(db.update("message_timeline", timelineValues, where, args) == 1) {
                "Expected one message_timeline row for ${args.last()}"
            }
            return
        }
        val savedTriggers =
            JSON_EACH_TIMELINE_TRIGGERS.map { triggerName ->
                val sql = readTriggerSql(db, triggerName)
                db.execSQL("DROP TRIGGER $triggerName")
                sql
            }
        check(db.update("message_timeline", timelineValues, where, args) == 1) {
            "Expected one message_timeline row for ${args.last()}"
        }
        check(
            db.update(
                "attachment_history",
                ContentValues().apply { put("slot_json", strippedSlotJson) },
                where,
                args,
            ) == 1,
        ) { "Expected one attachment_history row for ${args.last()}" }
        savedTriggers.forEach(db::execSQL)
    }

    /** Returns true when platform SQLite includes the JSON1 `json_each` table-valued function. */
    private fun hasJsonEach(db: SQLiteDatabase): Boolean =
        runCatching {
            db.rawQuery("SELECT 1 FROM json_each('[1]')", null).use { it.moveToFirst() }
        }.getOrDefault(false)

    /** Reads the exact `CREATE TRIGGER` DDL for [triggerName] from `sqlite_master`. */
    private fun readTriggerSql(
        db: SQLiteDatabase,
        triggerName: String,
    ): String =
        db
            .rawQuery(
                "SELECT sql FROM sqlite_master WHERE type = 'trigger' AND name = ?",
                arrayOf(triggerName),
            ).use { cursor ->
                check(cursor.moveToFirst()) { "Missing expected MDK trigger $triggerName" }
                cursor.getString(0)
            }

    /** Reads the existing `slot_json` for ([groupIdHex], [messageIdHex]) from `attachment_acquisition`. */
    private fun readOriginalSlotJson(
        db: SQLiteDatabase,
        groupIdHex: String,
        messageIdHex: String,
    ): String =
        db
            .rawQuery(
                "SELECT slot_json FROM attachment_acquisition WHERE group_id_hex = ? AND message_id_hex = ?",
                arrayOf(groupIdHex, messageIdHex),
            ).use { cursor ->
                check(cursor.moveToFirst()) { "Missing attachment_acquisition row for $messageIdHex" }
                cursor.getString(0)
            }

    /** Removes all `locator ` and `url ` fields from a JSON-encoded `imeta` tag array. */
    private fun stripLocatorFields(originalSlotJson: String): JSONArray {
        val original = JSONArray(originalSlotJson)
        val stripped = JSONArray()
        for (i in 0 until original.length()) {
            val field = original.getString(i)
            if (!field.startsWith("locator ") && !field.startsWith("url ")) {
                stripped.put(field)
            }
        }
        check(stripped.length() < original.length()) {
            "Expected at least one locator field to strip from $originalSlotJson"
        }
        return stripped
    }

    /** Verifies `attachment_acquisition` stays ready (`state = 3`) and matches `attachment_history` after triggers. */
    private fun verifyStrippedSlotConsistency(
        db: SQLiteDatabase,
        groupIdHex: String,
        messageIdHex: String,
        expectedSlotJson: String,
    ) {
        db
            .rawQuery(
                "SELECT q.state, q.body_completed, q.slot_json, h.visible, h.slot_json " +
                    "FROM attachment_acquisition q JOIN attachment_history h " +
                    "ON h.group_id_hex = q.group_id_hex AND h.message_id_hex = q.message_id_hex " +
                    "AND h.attachment_index = q.attachment_index " +
                    "AND h.source_message_id_hex = q.source_message_id_hex " +
                    "AND h.source_epoch = q.source_epoch " +
                    "WHERE q.group_id_hex = ? AND q.message_id_hex = ?",
                arrayOf(groupIdHex, messageIdHex),
            ).use { cursor ->
                check(cursor.moveToFirst()) { "Retained attachment lost source match after locator strip" }
                check(cursor.getInt(0) == 3 && cursor.getInt(1) == 1) {
                    "Expected ready retained attachment state=3/body_completed=1"
                }
                check(cursor.getInt(3) == 1) { "Expected attachment_history.visible = 1" }
                check(cursor.getString(2) == expectedSlotJson && cursor.getString(4) == expectedSlotJson) {
                    "Stripped slot_json diverged between attachment_acquisition and attachment_history"
                }
            }
    }

    /** Derives SQLCipher 4's 32-byte HMAC key via 2-iteration PBKDF2-HMAC-SHA512 over raw key bytes. */
    private fun deriveSqlCipher4HmacKey(
        encKey: ByteArray,
        headerSalt: ByteArray,
    ): ByteArray {
        val hmacSalt = ByteArray(SALT_SIZE) { i -> (headerSalt[i].toInt() xor SQLCIPHER_HMAC_SALT_MASK).toByte() }
        val mac = Mac.getInstance("HmacSHA512").apply { init(SecretKeySpec(encKey, "HmacSHA512")) }
        val u1 = mac.doFinal(hmacSalt + byteArrayOf(0, 0, 0, 1))
        val u2 = mac.doFinal(u1)
        return ByteArray(RAW_KEY_BYTES) { i -> (u1[i].toInt() xor u2[i].toInt()).toByte() }
    }

    /** Computes SQLCipher 4's per-page HMAC-SHA512 over `ciphertext || iv || le32(pageNumber)`. */
    private fun pageHmacSha512(
        hmacKey: ByteArray,
        buffer: ByteArray,
        offset: Int,
        length: Int,
        pageNumber: Int,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA512").apply { init(SecretKeySpec(hmacKey, "HmacSHA512")) }
        mac.update(buffer, offset, length)
        val pageBytes =
            ByteBuffer
                .allocate(4)
                .order(ByteOrder.LITTLE_ENDIAN)
                .putInt(pageNumber)
                .array()
        return mac.doFinal(pageBytes)
    }

    /** Computes standard HMAC-SHA256. */
    private fun hmacSha256(
        key: ByteArray,
        data: ByteArray,
    ): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }

    /** Writes an 8-byte big-endian length prefix followed by [part], matching MDK's `encode_hkdf_part`. */
    private fun ByteArrayOutputStream.writeHkdfPart(part: ByteArray) {
        val lengthBytes =
            ByteBuffer
                .allocate(8)
                .order(ByteOrder.BIG_ENDIAN)
                .putLong(part.size.toLong())
                .array()
        write(lengthBytes)
        write(part)
    }

    /** Decodes a lowercase/uppercase hex string into bytes. */
    private fun hexDecode(hex: String): ByteArray {
        check(hex.length % 2 == 0) { "Odd hex length ${hex.length}" }
        return ByteArray(hex.length / 2) { index ->
            hex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    /** Deletes SQLite WAL/SHM/journal sidecars next to [dbFile]. */
    private fun cleanupSidecars(dbFile: File) {
        listOf("-wal", "-shm", "-journal").forEach { suffix ->
            File(dbFile.parentFile, "${dbFile.name}$suffix").delete()
        }
    }
}
