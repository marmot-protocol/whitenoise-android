package dev.ipf.whitenoise.android.ui.group

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.scheduleSharedFileCleanup
import dev.ipf.whitenoise.android.share.OutboundShareStream
import dev.ipf.whitenoise.android.share.launchOutboundShare
import dev.ipf.whitenoise.android.share.outboundShareIntent
import dev.ipf.whitenoise.android.share.requireOutboundShareHostStarted
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.exportConversationTranscriptFile
import dev.ipf.whitenoise.android.state.presentFailure
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.activity
import kotlinx.coroutines.CancellationException
import java.io.File

/** Stages one transcript and lets the recipient read it after the chooser has closed. */
internal suspend fun ConversationController.shareConversationTranscript(context: Context) {
    val file =
        exportConversationTranscriptFile(context.cacheDir) {
            scheduleSharedFileCleanup(context)
        } ?: return
    var shared = false
    try {
        runCatchingCancellable {
            if (!ownsRetainedForegroundPresentation) throw CancellationException("transcript owner changed")
            val host = context.activity() ?: context
            requireOutboundShareHostStarted(host)
            val send = transcriptSendIntent(context, file)
            launchOutboundShare(host, send, context.getString(R.string.share)).getOrThrow()
            shared = true
        }.onFailure { error ->
            if (error is ActivityNotFoundException) {
                appState.present(
                    R.string.toast_couldnt_export_transcript,
                    AppText.Plain(context.getString(R.string.no_share_target_available)),
                    copyable = true,
                )
            } else {
                appState.presentFailure(
                    R.string.toast_couldnt_export_transcript,
                    "CONVERSATION_TRANSCRIPT_SHARE",
                    error,
                )
            }
        }
    } finally {
        // Keep launched shares within the reader window and cache budget. Account wipe removes them immediately.
        if (!shared) file.delete()
    }
}

/** Publishes a read-only JSON stream with the user-facing name instead of its account-scoped cache name. */
private fun transcriptSendIntent(
    context: Context,
    file: File,
): Intent {
    val name = file.name.replaceFirst(Regex("^account_[0-9a-f]{64}_"), "")
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file, name)
    return outboundShareIntent(null, listOf(OutboundShareStream(uri, "application/json"))).apply {
        putExtra(Intent.EXTRA_SUBJECT, name)
        putExtra(Intent.EXTRA_TITLE, name)
    }
}
