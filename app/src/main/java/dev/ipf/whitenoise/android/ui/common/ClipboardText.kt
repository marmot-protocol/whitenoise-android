package dev.ipf.whitenoise.android.ui.common

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context

/** Reads the primary clip as text for an explicit clipboard action. */
internal fun ClipboardManager.primaryClipPlainText(context: Context): String? = primaryClip?.plainText(context)

/** Coerces the first item when the caller can read the clip. */
internal fun ClipData.plainText(context: Context): String? =
    takeIf { it.itemCount > 0 }
        ?.getItemAt(0)
        ?.coerceToText(context)
        ?.toString()
