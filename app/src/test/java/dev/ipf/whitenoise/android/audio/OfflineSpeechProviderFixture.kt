package dev.ipf.whitenoise.android.audio

import android.app.Application
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.content.pm.SigningInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.speech.RecognitionService
import androidx.compose.ui.text.input.TextFieldValue
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowContentResolver
import java.security.cert.CertificateFactory

/**
 * Installs speech providers into Robolectric's package manager.
 *
 * The offline provider carries its real public signing certificate, so White Noise's own signer check runs
 * unchanged and no test needs a way around it.
 */
internal class OfflineSpeechProviderFixture(
    private val context: Application,
) {
    /** Installs Offline Speech to Text as a build that declares [preferredWordsMax], or nothing when null. */
    fun installOffline(
        preferredWordsMax: Int? = 1_000,
        versionCode: Long = 90L,
        signature: Signature = offlineSigner(),
    ) = install(
        service = offlineSpeechRecognitionService,
        versionCode = versionCode,
        signature = signature,
        capabilities =
            Bundle().apply {
                preferredWordsMax?.let { putInt(OFFLINE_SPEECH_TO_TEXT_CAPABILITY_PREFERRED_WORDS, it) }
            },
    )

    /** Installs one recognition service that dictation may discover. */
    fun install(
        service: ComponentName,
        versionCode: Long = 7L,
        signature: Signature = Signature(byteArrayOf(1, 2, 3)),
        capabilities: Bundle = Bundle(),
    ) {
        val application =
            ApplicationInfo().apply {
                packageName = service.packageName
                enabled = true
            }
        val info =
            ServiceInfo().apply {
                packageName = service.packageName
                name = service.className
                enabled = true
                exported = true
                permission = "android.permission.BIND_RECOGNITION_SERVICE"
                applicationInfo = application
                metaData = capabilities
            }
        val packages = shadowOf(context.packageManager)
        packages.installPackage(
            PackageInfo().apply {
                packageName = service.packageName
                longVersionCode = versionCode
                applicationInfo = application
                signingInfo = SigningInfo().also { shadowOf(it).setSignatures(arrayOf(signature)) }
            },
        )
        packages.addOrUpdateService(info)
        packages.addResolveInfoForIntent(
            Intent(RecognitionService.SERVICE_INTERFACE),
            ResolveInfo().apply { serviceInfo = info },
        )
    }

    /** Publishes [provider] at the failure authority, owned by [owner]. */
    fun publishFailures(
        provider: ContentProvider,
        owner: String = OFFLINE_SPEECH_TO_TEXT_PACKAGE,
    ) {
        shadowOf(context.packageManager).addOrUpdateProvider(
            ProviderInfo().apply {
                packageName = owner
                name = "$owner.FailureProvider"
                authority = OFFLINE_SPEECH_FAILURE_AUTHORITY
                exported = true
                enabled = true
                applicationInfo =
                    ApplicationInfo().apply {
                        packageName = owner
                        enabled = true
                    }
            },
        )
        ShadowContentResolver.registerProviderInternal(OFFLINE_SPEECH_FAILURE_AUTHORITY, provider)
    }

    /** Reads the published certificate that production pins by digest. */
    private fun offlineSigner(): Signature =
        checkNotNull(javaClass.getResourceAsStream("/speech-provider/offline-speech-to-text-signer.pem")).use {
            Signature(CertificateFactory.getInstance("X.509").generateCertificate(it).encoded)
        }
}

/** Answers like the provider's own failure table: at most one row with its four documented columns. */
internal class FakeSpeechFailureProvider(
    private val reason: String?,
    private val ageMillis: Long = 0L,
    private val beforeAnswer: () -> Unit = {},
) : ContentProvider() {
    /** Every address and column list that was asked for, in order. */
    val queries = mutableListOf<Pair<Uri, List<String>>>()

    /** Nothing needs preparing. */
    override fun onCreate(): Boolean = true

    /** Returns the stored failure in the caller's column order, or no row at all. */
    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val columns = projection?.toList() ?: listOf("reason", "fixable_in_app", "model_installed", "age_ms")
        synchronized(queries) { queries += uri to columns }
        beforeAnswer()
        val row = mapOf("reason" to reason, "fixable_in_app" to 1, "model_installed" to 0, "age_ms" to ageMillis)
        return MatrixCursor(columns.toTypedArray()).apply {
            if (reason != null) addRow(columns.map(row::get))
        }
    }

    /** The table has no public type. */
    override fun getType(uri: Uri): String? = null

    /** The table is read only. */
    override fun insert(
        uri: Uri,
        values: ContentValues?,
    ): Uri? = null

    /** The table is read only. */
    override fun delete(
        uri: Uri,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    /** The table is read only. */
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}

/** A dictation into [group] with nothing typed yet. */
internal fun offlineSpeechTarget(group: String = "group"): ConversationDictationTarget =
    ConversationDictationTarget(
        accountRef = "account",
        groupIdHex = group,
        capturedDraft = TextFieldValue(""),
        capturedDraftRevision = 0L,
        mode = ConversationDictationMode.InApp,
    )

/** A session owner that needs no callbacks. */
internal object QuietRecognitionListener : ConversationDictationRecognitionListener {
    /** Ignored. */
    override fun onReady() = Unit

    /** Ignored. */
    override fun onEndOfSpeech() = Unit

    /** Ignored. */
    override fun onResult(transcript: String?) = Unit

    /** Ignored. */
    override fun onError(error: ConversationDictationFailure) = Unit
}
