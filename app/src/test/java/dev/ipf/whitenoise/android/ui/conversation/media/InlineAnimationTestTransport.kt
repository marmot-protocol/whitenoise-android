package dev.ipf.whitenoise.android.ui.conversation.media

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Drawable
import dev.ipf.whitenoise.android.media.sandbox.AnimationSessionControl
import dev.ipf.whitenoise.android.media.sandbox.IsolatedAnimationDrawable
import dev.ipf.whitenoise.android.media.sandbox.MediaDecodeTransport
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import java.util.concurrent.CopyOnWriteArrayList

/** Replaces only IPC in row integration tests, returning the production raw-pixel drawable. */
internal class InlineAnimationTestTransport : MediaDecodeTransport by TestMediaDecodeTransport {
    val animations = CopyOnWriteArrayList<IsolatedAnimationDrawable>()

    override fun animation(
        bytes: ByteArray,
        edge: Int,
    ): Drawable {
        check(edge == INLINE_ANIMATION_MAX_EDGE_PX)
        val session =
            object : AnimationSessionControl {
                private var open = true

                override fun play() = Unit

                override fun pause() = Unit

                override fun isOpen() = open

                override fun close() {
                    open = false
                }
            }
        return IsolatedAnimationDrawable(pixels(Color.RED), session).also(animations::add)
    }

    /** Generates one solid-colour frame for visible before/after assertions. */
    fun pixels(color: Int): Bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
}

/** Publishes synthetic host visibility without starting the app's native foreground services. */
internal fun showInlineTestConversation(
    state: dev.ipf.whitenoise.android.state.WhiteNoiseAppState,
    group: String?,
) {
    val visibility =
        dev.ipf.whitenoise.android.state.NotificationSuppression(
            inForeground = true,
            activeConversationAccountRef = state.activeAccountRef,
            activeConversationGroupIdHex = group,
        )
    state.javaClass
        .getDeclaredMethod("updateNotificationSuppression", visibility.javaClass)
        .apply { isAccessible = true }
        .invoke(state, visibility)
}

/** Makes the chat the place where attachments open, as the app shell does while the transcript is on screen. */
internal fun openInlineTestChat(state: dev.ipf.whitenoise.android.state.WhiteNoiseAppState) =
    state.attachmentOpens.setDestination(
        dev.ipf.whitenoise.android.state.AttachmentOpenDestination(
            accountRef = dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.ACCOUNT,
            groupIdHex = dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.GROUP,
            navigationGeneration = 1L,
        ),
    )
