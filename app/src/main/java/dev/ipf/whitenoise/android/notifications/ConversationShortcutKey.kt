package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.util.AtomicFile
import androidx.core.content.pm.ShortcutManagerCompat
import dev.ipf.whitenoise.android.share.liveCardShortcutIds
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val SHORTCUT_KEY_NAME = "conversation_shortcut_id_key"
private const val SHORTCUT_KEY_BYTES = 32
private const val SHORTCUT_HMAC = "HmacSHA256"
private const val SHORTCUT_DIGEST_HEX_CHARS = 32
private const val UNSIGNED_BYTE_MASK = 0xff

/**
 * Install-local HMAC-SHA256 key for conversation and Direct Share shortcut IDs (#5135).
 * Persisted in app-private no-backup storage (matching `SharedPlaintextNames`) so a co-resident app
 * cannot derive `EXTRA_SHORTCUT_ID` from `(accountRef, groupIdHex)` alone.
 */
internal object ConversationShortcutKey {
    private val lock = Any()
    private var attachedDirectory: File? = null
    private var cachedPath: String? = null
    private var cachedKey: ByteArray? = null
    private val ephemeralFallbackKey: ByteArray by lazy {
        ByteArray(SHORTCUT_KEY_BYTES).also(SecureRandom()::nextBytes)
    }

    /** Binds the app's no-backup directory at process start without doing disk I/O on the caller thread. */
    fun attach(context: Context) {
        val dir = context.noBackupFilesDir
        synchronized(lock) {
            attachedDirectory = dir
            if (cachedPath != dir.absolutePath) {
                cachedPath = null
                cachedKey = null
            }
        }
    }

    /**
     * Loads or creates the install key off-main; when a fresh key is created on an upgraded install, removes
     * non-card legacy Direct Share dynamic shortcuts so chat-list refresh republishes them under keyed IDs.
     */
    fun warmAndPurgeLegacyShortcuts(context: Context) {
        val dir = context.noBackupFilesDir
        val created =
            synchronized(lock) {
                attachedDirectory = dir
                loadOrCreateLocked(dir).second
            }
        if (created) {
            purgeLegacyDirectShareShortcuts(context.applicationContext)
        }
    }

    /** Computes the install-keyed HMAC-SHA256 prefix for [input], optionally scoped to [context]'s install dir. */
    fun hmacHex(
        input: String,
        context: Context? = null,
    ): String {
        val key = resolveKey(context)
        val mac = Mac.getInstance(SHORTCUT_HMAC).apply { init(SecretKeySpec(key, SHORTCUT_HMAC)) }
        val digest = mac.doFinal(input.toByteArray(Charsets.UTF_8))
        return digest
            .joinToString(separator = "") { "%02x".format(it.toInt() and UNSIGNED_BYTE_MASK) }
            .take(SHORTCUT_DIGEST_HEX_CHARS)
    }

    private fun resolveKey(context: Context?): ByteArray =
        synchronized(lock) {
            val dir = context?.noBackupFilesDir ?: attachedDirectory
            val cached = cachedKey
            when {
                dir == null -> ephemeralFallbackKey
                cached != null && cachedPath == dir.absolutePath -> cached
                else -> loadOrCreateLocked(dir).first
            }
        }

    private fun loadOrCreateLocked(directory: File): Pair<ByteArray, Boolean> {
        directory.mkdirs()
        val keyFile = AtomicFile(File(directory, SHORTCUT_KEY_NAME))
        var created = false
        val key =
            try {
                keyFile.readFully()
            } catch (_: FileNotFoundException) {
                created = true
                writeNewKey(keyFile)
            }
        check(key.size == SHORTCUT_KEY_BYTES) { "invalid conversation shortcut key" }
        cachedPath = directory.absolutePath
        cachedKey = key
        return key to created
    }

    private fun writeNewKey(keyFile: AtomicFile): ByteArray {
        val generated = ByteArray(SHORTCUT_KEY_BYTES).also(SecureRandom()::nextBytes)
        val output = keyFile.startWrite()
        try {
            output.write(generated)
            keyFile.finishWrite(output)
        } catch (error: IOException) {
            keyFile.failWrite(output)
            throw error
        }
        val persisted = keyFile.readFully()
        check(persisted.contentEquals(generated)) { "could not persist conversation shortcut key" }
        return persisted
    }

    private fun purgeLegacyDirectShareShortcuts(context: Context) {
        runCatching {
            val cardIds = liveCardShortcutIds(context)
            val staleIds =
                ShortcutManagerCompat
                    .getDynamicShortcuts(context)
                    .filter { shortcut ->
                        val isShareTarget =
                            shortcut.categories?.contains(CONVERSATION_SHARE_TARGET_CATEGORY) == true
                        isConversationShortcutId(shortcut.id) && isShareTarget && shortcut.id !in cardIds
                    }.map { it.id }
            if (staleIds.isNotEmpty()) {
                ShortcutManagerCompat.removeDynamicShortcuts(context, staleIds)
            }
        }
    }
}
