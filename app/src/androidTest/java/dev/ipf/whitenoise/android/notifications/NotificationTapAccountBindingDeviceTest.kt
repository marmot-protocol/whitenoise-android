package dev.ipf.whitenoise.android.notifications

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Parcel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.MainActivity
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.parseNotificationTarget
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/**
 * An unsigned notification tap opens a chat only for the account its stored token was issued for. The intent goes
 * through a real PendingIntent and real Intent parceling, and is resolved against the on-device token preferences.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class NotificationTapAccountBindingDeviceTest {
    private lateinit var context: Context
    private lateinit var tokens: NotificationTapTokens
    private val run = UUID.randomUUID().toString()
    private val accountA = "account-a-$run"
    private val accountB = "account-b-$run"
    private val keyA = "tap-binding-a-$run"
    private val keyB = "tap-binding-b-$run"
    private val pendingIntents = mutableListOf<PendingIntent>()

    private val targetA = NotificationTarget(accountA, "group-a", null, NotificationTargetKind.MESSAGE)

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        tokens = NotificationTapTokens.create(context)
    }

    @After
    fun tearDown() {
        pendingIntents.forEach { it.cancel() }
        tokens.remove(keyA)
        tokens.remove(keyB)
    }

    @Test
    fun deliveredTapOpensTheChatOfTheAccountThatIssuedTheToken() {
        val delivered = deliver(tapIntent(targetA, keyA, tokens.tokenFor(keyA, accountA)))

        assertEquals(targetA, resolve(delivered))
    }

    @Test
    fun deliveredTapNamingAnotherAccountResolvesToNoTarget() {
        val token = tokens.tokenFor(keyA, accountA)
        val swapped = deliver(tapIntent(targetA, keyA, token))
        NotificationNavigation.applyTargetExtras(swapped, targetA.copy(accountRef = accountB))
        assertNull(resolve(swapped))

        // A token that is valid for another account's notification does not authorize this notification.
        val foreignToken = tokens.tokenFor(keyB, accountB)
        assertNull(resolve(deliver(tapIntent(targetA, keyA, foreignToken))))
        assertEquals(targetA, resolve(deliver(tapIntent(targetA, keyA, token))))
    }

    @Test
    fun deliveredTapWithAnUnknownTokenResolvesToNoTarget() {
        tokens.tokenFor(keyA, accountA)
        val forged = "A".repeat(FORGED_TOKEN_LENGTH)

        assertNull(resolve(deliver(tapIntent(targetA, keyA, forged))))
        assertNull(resolve(deliver(tapIntent(targetA, keyB, tokens.tokenFor(keyA, accountA)))))
    }

    private fun tapIntent(
        target: NotificationTarget,
        key: String,
        token: String,
    ): Intent =
        Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            NotificationNavigation.applyToIntent(this, target, key, token)
        }

    /** Registers the intent with the platform as a content intent, then returns it as the platform would parcel it. */
    private fun deliver(intent: Intent): Intent {
        val pending =
            PendingIntent.getActivity(
                context,
                NotificationNavigation.requestCode(intent.dataString.orEmpty()),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        assertNotNull(pending)
        pendingIntents += pending
        val parcel = Parcel.obtain()
        return try {
            intent.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            Intent.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun resolve(intent: Intent): NotificationTarget? =
        parseNotificationTarget(
            intent = intent,
            retainPendingShareOnRecreation = false,
            retainNotification = false,
            pinTarget = null,
            tokens = tokens,
        )

    private companion object {
        const val FORGED_TOKEN_LENGTH = 32
    }
}
