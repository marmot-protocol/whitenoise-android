package dev.ipf.whitenoise.android.widget

import android.content.Context
import android.os.Looper
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.SecureStoreKeyProvider
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import kotlinx.coroutines.job
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Replaces the widget store's Keystore key with an in-memory one, since Robolectric has no Keystore, calls [onKey]
 * on every store read or write, and starts from an empty store.
 */
internal fun Context.installWidgetTestKey(onKey: () -> Unit = {}) {
    ConversationWidgetConfiguration.installKeyProvider(
        object : SecureStoreKeyProvider {
            override fun secretKey(): SecretKey {
                onKey()
                return SecretKeySpec(ByteArray(32) { 7 }, "AES")
            }
        },
    )
    getSharedPreferences("conversation_widget_choices.keystore", 0)
        .edit()
        .clear()
        .commit()
}

/**
 * An app state whose MarmotKit fake lists [accounts], answers a group-details read with [groupDetails] and refuses
 * every other call. The state starts with the same accounts published.
 */
internal fun Context.widgetTestState(
    accounts: () -> List<AccountSummaryFfi>,
    groupDetails: (account: String, group: String) -> Any = { _, _ -> error("no group details") },
    profileDisplayNameReader: (suspend (String) -> String?)? = null,
): WhiteNoiseAppState {
    val interfaces = arrayOf(MarmotInterface::class.java)
    val marmot =
        Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, interfaces) { proxy, method, arguments ->
            val args = arguments.orEmpty()
            when (method.name) {
                "listAccounts" -> accounts()
                "groupDetails" -> groupDetails(args[0] as String, args[1] as String)
                "userProfile" -> null
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args.firstOrNull()
                "toString" -> "WidgetTestMarmot"
                else -> throw UnsupportedOperationException(method.name)
            }
        } as MarmotInterface
    val published = accounts()
    return WhiteNoiseAppState(
        context = this,
        draftStore = DraftStore.forContext(this),
        accountIdHexResolver = { null },
        profileDisplayNameReader = profileDisplayNameReader,
        accounts = published,
        activeAccountRef = published.firstOrNull()?.label,
        initialMarmotRuntime = AppMarmotRuntime("widget-test", marmot),
    )
}

/** Runs [start], then the main looper, until every coroutine [start] launched on the application scope ends. */
internal fun <T> WhiteNoiseApplication.awaitApplicationWork(start: () -> T): T {
    val scope = applicationScope.coroutineContext.job
    val before = scope.children.toSet()
    val result = start()
    val launched = scope.children.toSet() - before
    idleMainUntil { launched.none { it.isActive } }
    return result
}

/** Runs the main looper, polling while background threads work, until [done] holds or five seconds pass. */
internal fun idleMainUntil(done: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    shadowOf(Looper.getMainLooper()).idle()
    while (!done()) {
        check(System.nanoTime() < deadline) { "condition not reached" }
        Thread.sleep(5)
        shadowOf(Looper.getMainLooper()).idle()
    }
}
