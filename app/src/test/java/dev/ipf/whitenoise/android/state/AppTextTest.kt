package dev.ipf.whitenoise.android.state

import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppTextTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun plainResolvesToItsLiteralValue() {
        assertEquals("already localized", AppText.Plain("already localized").resolve(context))
    }

    @Test
    fun plainPreservesAnEmptyValue() {
        // Callers pass engine-supplied detail through Plain, which can be empty.
        assertEquals("", AppText.Plain("").resolve(context))
    }

    @Test
    fun resourceWithoutArgumentsResolvesTheString() {
        assertEquals(context.getString(R.string.retry), AppText.Resource(R.string.retry).resolve(context))
    }

    @Test
    fun resourceWithArgumentsFormatsThem() {
        val expected = context.getString(R.string.group_title_invite_from, "alice")

        assertEquals(expected, AppText.Resource(R.string.group_title_invite_from, listOf("alice")).resolve(context))
    }

    @Test
    fun resourceWithoutArgumentsSkipsTheFormattingOverload() {
        // A bare string containing a literal % would throw if it were formatted.
        assertEquals(emptyList<Any>(), AppText.Resource(R.string.retry).args)
        assertEquals(context.getString(R.string.retry), AppText.Resource(R.string.retry).resolve(context))
    }

    /** A plural toast reads one chat singular and two chats plural, with the count filled in. */
    @Test
    fun pluralPicksTheEnglishFormForItsQuantity() {
        val staged = R.plurals.toast_share_staged_other_chats

        assertEquals("Also staged in 1 other chat", AppText.Plural(staged, 1).resolve(context))
        assertEquals("Also staged in 2 other chats", AppText.Plural(staged, 2).resolve(context))
    }

    /** A Russian plural toast picks its form from the count's last digits, so 21 reads singular and 11 plural. */
    @Test
    @Config(qualifiers = "ru")
    fun pluralPicksTheRussianFormForItsQuantity() {
        val ru = ApplicationProvider.getApplicationContext<android.content.Context>()
        val staged = R.plurals.toast_share_staged_other_chats

        assertEquals("Также подготовлено ещё в 21 чате", AppText.Plural(staged, 21).resolve(ru))
        assertEquals("Также подготовлено ещё в 11 чатах", AppText.Plural(staged, 11).resolve(ru))
    }

    @Test
    fun equalityFollowsTheDataContract() {
        // AppText rides in state objects compared for change detection.
        assertEquals(AppText.Plain("x"), AppText.Plain("x"))
        assertEquals(
            AppText.Resource(R.string.retry, listOf("a")),
            AppText.Resource(R.string.retry, listOf("a")),
        )
    }
}
