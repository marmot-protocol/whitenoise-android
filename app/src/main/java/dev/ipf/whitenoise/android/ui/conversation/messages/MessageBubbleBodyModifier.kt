package dev.ipf.whitenoise.android.ui.conversation.messages

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

/** Start-aligned body modifier that fills the bubble width under a reply quote or media. */
internal fun ColumnScope.messageBubbleBodyModifier(
    hasReplyPreview: Boolean,
    hasMedia: Boolean,
): Modifier =
    Modifier
        .align(Alignment.Start)
        // A text-only reply fills the quote-widened bubble. A media caption
        // fills the media card so its time/status cluster reaches the same
        // trailing edge as an ordinary full-width bubble footer.
        .then(if (hasMedia || hasReplyPreview) Modifier.fillMaxWidth() else Modifier)
