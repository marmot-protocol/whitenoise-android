package dev.ipf.whitenoise.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.BadParcelableException
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** An exported launch whose extras cannot be unparcelled is routed as no intent instead of crashing the Activity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 33])
class InboundIntentExtrasTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun anIntentWithUnreadableExtrasIsDropped() {
        assertNull(readableInboundIntent(unreadableSendMultiple()))
    }

    @Test
    fun aReadableIntentAndNoIntentPassThrough() {
        val share =
            Intent(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(Uri.parse("content://a/1")))

        assertSame(share, readableInboundIntent(share))
        assertNull(readableInboundIntent(null))
    }

    @Test
    fun aRestoredLaunchWithUnreadableExtrasIsNotRouted() {
        val launch = Intent(Intent.ACTION_VIEW, Uri.parse("whitenoise://profile/x"))

        assertNull(restoredLaunchIntent(context, unreadableSendMultiple(), pendingLink = null, savedState = Bundle()))
        assertSame(launch, restoredLaunchIntent(context, launch, pendingLink = null, savedState = null))
    }
}

/** A launch carrying a Parcelable this app cannot load: every extras read throws, as Android does when unparcelling. */
internal fun unreadableSendMultiple(): Intent =
    object : Intent(ACTION_SEND_MULTIPLE) {
        override fun getExtras(): Bundle = throw BadParcelableException("ClassNotFoundException when unmarshalling")
    }
