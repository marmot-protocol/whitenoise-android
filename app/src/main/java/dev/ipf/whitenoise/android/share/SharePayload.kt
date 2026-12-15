package dev.ipf.whitenoise.android.share

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.IntentCompat
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.ui.conversation.media.coerceResolvedMime

/**
 * Parsed inbound share payload from [Intent.ACTION_SEND] or
 * [Intent.ACTION_SEND_MULTIPLE]. Never log instances — they may carry plaintext
 * user content from another app.
 */
data class SharePayload(
    val text: String?,
    val streamUris: List<Uri>,
    val intentMimeType: String?,
    val importReady: Boolean = false,
    val importErrors: List<ShareImportError> = emptyList(),
    val importRejectedCount: Int = 0,
    val importImageLimitBytes: Long? = null,
    val importDocumentLimitBytes: Long? = null,
    val importBatchLimitBytes: Long? = null,
) {
    /** A nonblank caption, stream, or typed recovery error makes the request actionable without sending it. */
    fun isSupported(): Boolean = !text.isNullOrBlank() || streamUris.isNotEmpty() || importErrors.isNotEmpty()
}

/** Returns a supported share payload, or null for empty/malformed/unsupported intents. */
fun parseShareIntent(intent: Intent?): SharePayload? {
    intent ?: return null
    return try {
        when (intent.action) {
            Intent.ACTION_SEND -> parseSendIntent(intent)
            Intent.ACTION_SEND_MULTIPLE -> parseSendMultipleIntent(intent)
            else -> null
        }
    } catch (_: RuntimeException) {
        // Foreign extras that fail to unparcel (BadParcelableException, ClassCastException) are not a share.
        null
    }
}

/** Extracts one grant URI and unmodified nonblank text from ACTION_SEND without accessing the provider. */
private fun parseSendIntent(intent: Intent): SharePayload? {
    val text = intent.extractShareText()
    val streams = intent.extractSingleStream()
    val payload =
        SharePayload(
            text = text,
            streamUris = streams,
            intentMimeType = intent.type?.takeIf { it.isNotBlank() },
        )
    return payload.takeIf { it.isSupported() }
}

/** Preserves multiple-URI ordering and caption formatting; actual access and byte budgets belong to intake. */
private fun parseSendMultipleIntent(intent: Intent): SharePayload? {
    val text = intent.extractShareText()
    val streams = intent.extractMultipleStreams()
    val payload =
        SharePayload(
            text = text,
            streamUris = streams,
            intentMimeType = intent.type?.takeIf { it.isNotBlank() },
        )
    return payload.takeIf { it.isSupported() }
}

/** Keeps the exact nonblank CharSequence text, including indentation and trailing newlines. */
private fun Intent.extractShareText(): String? =
    getCharSequenceExtra(Intent.EXTRA_TEXT)
        ?.toString()
        ?.takeIf { it.isNotBlank() }

/** Reads a typed nonempty URI extra without opening its temporary grant. */
private fun Intent.extractSingleStream(): List<Uri> {
    val stream = IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java) ?: return emptyList()
    return listOfNotNull(stream.takeIf { !it.toString().isBlank() })
}

/** Uses typed stream extras or ClipData fallback, dropping empty duplicates while preserving first occurrence order. */
private fun Intent.extractMultipleStreams(): List<Uri> {
    // Below API 34 the typed getter does not check elements, so read untyped and keep only Uri entries.
    @Suppress("DEPRECATION")
    val streamItems = extras?.get(Intent.EXTRA_STREAM) as? List<*>
    val fromExtra =
        streamItems
            ?.mapNotNull { item -> (item as? Uri)?.takeIf { !it.toString().isBlank() } }
            .orEmpty()
    val clip = clipData
    return when {
        fromExtra.isNotEmpty() -> fromExtra.distinct()
        clip == null -> emptyList()
        else ->
            buildList {
                for (index in 0 until clip.itemCount) {
                    clip
                        .getItemAt(index)
                        .uri
                        ?.takeIf { !it.toString().isBlank() }
                        ?.let(::add)
                }
            }.distinct()
    }
}

/** MIME-resolved share content that can be applied to one or more local drafts on Main. */
internal data class PreparedInboundShare(
    val text: String?,
    val streamStaging: ShareStreamStaging?,
)

/**
 * Stage an inbound share into one or more chats without invoking any send,
 * publish, or upload path. Text is merged through the MDK draft boundary; streams land in
 * [ShareStagingStore] for the conversation media preview flow.
 */
class ShareInboundStager(
    private val stageText: (accountRef: String, groupIdHex: String, text: String) -> Unit,
    private val shareStaging: ShareStagingStore,
    private val resolveMime: (Context, Uri) -> String,
) {
    internal constructor(
        draftStore: DraftStore,
        shareStaging: ShareStagingStore,
        resolveMime: (Context, Uri) -> String,
    ) : this(
        stageText = draftStore::mergeText,
        shareStaging = shareStaging,
        resolveMime = resolveMime,
    )

    /** Resolves provider MIME metadata; callers choose the appropriate I/O dispatcher. */
    internal fun prepare(
        context: Context,
        payload: SharePayload,
    ): PreparedInboundShare =
        PreparedInboundShare(
            text = payload.text?.takeIf { it.isNotBlank() },
            streamStaging =
                payload.streamUris
                    .takeIf { it.isNotEmpty() }
                    ?.let { uris ->
                        classifyImportedShareStreams(
                            uris = uris,
                            resolveMime = { uri -> resolveMime(context, uri) },
                            intentMimeType = payload.intentMimeType,
                            importReady = payload.importReady,
                        )
                    },
        )

    /** Applies already-prepared content without content-provider calls. */
    internal fun stagePreparedToChats(
        accountIdHex: String,
        groupIds: List<String>,
        prepared: PreparedInboundShare,
        draftAccountRef: String,
    ) {
        if (accountIdHex.isBlank() || groupIds.isEmpty()) return
        var textStaged = false
        var streamsStaged = false
        groupIds.forEach { groupIdHex ->
            if (groupIdHex.isBlank()) return@forEach
            prepared.text?.let { text ->
                stageText(draftAccountRef, groupIdHex, text)
                textStaged = true
            }
            prepared.streamStaging?.takeUnless { it.isEmpty() }?.let { staging ->
                shareStaging.stage(accountIdHex, groupIdHex, staging)
                streamsStaged = true
            }
        }
        if (textStaged && !streamsStaged) shareStaging.notifyTextStaged()
    }

    /** Convenience path for non-first-frame callers that may prepare synchronously. */
    fun stageToChats(
        context: Context,
        accountIdHex: String,
        groupIds: List<String>,
        payload: SharePayload,
        draftAccountRef: String,
    ) {
        stagePreparedToChats(
            accountIdHex = accountIdHex,
            groupIds = groupIds,
            prepared = prepare(context, payload),
            draftAccountRef = draftAccountRef,
        )
    }
}

/** Resolves provider type through the existing guarded MIME adapter; caller preparation chooses the I/O dispatcher. */
internal fun shareResolveMime(
    context: Context,
    uri: Uri,
): String = coerceResolvedMime { context.contentResolver.getType(uri) }

/**
 * Gate for URIs another app hands us (share intents, keyboard and clipboard paste).
 *
 * We open these URIs with our own permissions. A `file:` URI or a URI naming one of our own providers would make
 * us read app-private plaintext, such as decrypted attachments in the FileProvider cache, and attach it to an
 * outgoing message. Only `content:` URIs served by another app pass.
 */
internal object ForeignContentSource {
    /**
     * The URI ContentResolver will actually route to, or null when [uri] is not a `content:` URI with an authority.
     * ContentResolver drops Android's `user@` prefix before choosing a provider, so the gate does too. Callers keep
     * the original URI for the read so the sender's grant still applies.
     */
    fun providerUri(uri: Uri): Uri? =
        uri.authority
            ?.takeIf { uri.scheme == ContentResolver.SCHEME_CONTENT }
            ?.substringAfterLast('@')
            ?.takeIf { it.isNotBlank() }
            ?.let { authority -> uri.buildUpon().authority(authority).build() }

    /** True when [providerUri] resolves to a provider running under this app's uid. */
    fun isAppOwned(
        context: Context,
        providerUri: Uri,
    ): Boolean =
        context.packageManager
            .resolveContentProvider(providerUri.authority.orEmpty(), 0)
            ?.applicationInfo
            ?.uid == context.applicationInfo.uid

    /** True when [uri] is a `content:` URI served by another app. */
    fun isForeign(
        uri: Uri,
        isAppOwned: (Uri) -> Boolean,
    ): Boolean {
        val provider = providerUri(uri) ?: return false
        return !isAppOwned(provider)
    }
}
