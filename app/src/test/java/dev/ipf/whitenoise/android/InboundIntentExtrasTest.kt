package dev.ipf.whitenoise.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.BadParcelableException
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** An exported launch whose extras cannot be unparcelled is routed as no intent instead of crashing the Activity. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 36])
class InboundIntentExtrasTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun anIntentWithUnreadableExtrasIsDropped() {
        assertNull(readableInboundIntent(unreadableSendMultiple()))
    }

    /**
     * A real parcelled launch: from API 33 the bundle opens and its other extras read, and only the one Parcelable
     * this app cannot load throws, so the guard has to decode every value before routing reads any.
     */
    @Test
    fun aParcelledLaunchWithOneUnloadableValueIsDropped() {
        val launch = parcelled(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "hi").putExtra("x", Unloadable()))

        assertNull(readableInboundIntent(launch))
        val readable = parcelled(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "hi"))
        assertEquals("hi", readableInboundIntent(readable)?.getStringExtra(Intent.EXTRA_TEXT))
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

/** Sends [intent] through a Parcel, as Android delivers an exported launch from another app. */
private fun parcelled(intent: Intent): Intent {
    val parcel = Parcel.obtain()
    return try {
        intent.writeToParcel(parcel, 0)
        parcel.setDataPosition(0)
        Intent.CREATOR.createFromParcel(parcel).apply { setExtrasClassLoader(Unloadable::class.java.classLoader) }
    } finally {
        parcel.recycle()
    }
}

/** A Parcelable whose class the receiving app cannot load: decoding it fails as a missing class does. */
private class Unloadable : Parcelable {
    override fun describeContents() = 0

    override fun writeToParcel(
        dest: Parcel,
        flags: Int,
    ) = dest.writeInt(1)

    companion object CREATOR : Parcelable.Creator<Unloadable> {
        override fun createFromParcel(source: Parcel): Unloadable = throw BadParcelableException(MISSING_CLASS)

        private const val MISSING_CLASS = "ClassNotFoundException when unmarshalling"

        override fun newArray(size: Int): Array<Unloadable?> = arrayOfNulls(size)
    }
}

/** A launch carrying a Parcelable this app cannot load: every extras read throws, as Android does when unparcelling. */
internal fun unreadableSendMultiple(): Intent =
    object : Intent(ACTION_SEND_MULTIPLE) {
        override fun getExtras(): Bundle = throw BadParcelableException("ClassNotFoundException when unmarshalling")
    }
