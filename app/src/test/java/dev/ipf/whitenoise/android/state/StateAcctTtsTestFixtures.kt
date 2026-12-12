package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.ChatNotificationSettingsFfi
import dev.ipf.marmotkit.DeviceLinkPromptFfi
import dev.ipf.marmotkit.DeviceLinkPromptStateFfi
import dev.ipf.marmotkit.DeviceLinkSnapshotFfi
import dev.ipf.marmotkit.LinkChatProgressFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NewDeviceLinkStateFfi
import dev.ipf.marmotkit.TimelineMessageRecordFfi
import dev.ipf.whitenoise.android.audio.tts.TtsController
import dev.ipf.whitenoise.android.audio.tts.TtsEngineCatalog
import dev.ipf.whitenoise.android.audio.tts.TtsEngineResolver
import dev.ipf.whitenoise.android.audio.tts.TtsFactory
import dev.ipf.whitenoise.android.audio.tts.TtsHistoryPager
import dev.ipf.whitenoise.android.audio.tts.TtsSpeakableEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertTrue
import java.lang.reflect.Proxy
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

internal fun testAesKey(fill: Byte? = null): SecretKey =
    if (fill != null) {
        SecretKeySpec(ByteArray(32) { fill }, "AES")
    } else {
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    }

internal fun fixedKeyProvider(key: SecretKey): SecureStoreKeyProvider = dynamicKeyProvider { key }

internal fun dynamicKeyProvider(provide: () -> SecretKey): SecureStoreKeyProvider =
    object : SecureStoreKeyProvider {
        override fun secretKey(): SecretKey = provide()
    }

internal class TestCountingKeyProvider(
    private val secret: SecretKey,
) : SecureStoreKeyProvider {
    private val count = AtomicInteger(0)
    val uses: Int get() = count.get()

    override fun secretKey(): SecretKey = secret.also { count.incrementAndGet() }
}

internal fun Context.privatePrefs(name: String): SharedPreferences = getSharedPreferences(name, Context.MODE_PRIVATE)

internal fun Context.clearPrefs(vararg names: String) = names.forEach { privatePrefs(it).edit().clear().commit() }

internal class SwitchableTtsEngineCatalog(
    var defaultPackage: String,
    private val labelOverride: String? = null,
) : TtsEngineCatalog {
    var packages = listOf(defaultPackage)

    override fun installedEngines(tts: TextToSpeech): List<TextToSpeech.EngineInfo> =
        packages.map { pkg ->
            TextToSpeech.EngineInfo().apply {
                name = pkg
                label = labelOverride ?: pkg
            }
        }

    override fun defaultEnginePackage(tts: TextToSpeech) = defaultPackage

    override fun connectedEnginePackage(
        tts: TextToSpeech,
        requestedPackage: String?,
    ) = requestedPackage ?: defaultPackage
}

internal fun Context.testTtsEngineResolver(
    catalog: SwitchableTtsEngineCatalog,
    initTimeoutMs: Long? = null,
    silent: TextToSpeech? = null,
    nextTts: (String?) -> TextToSpeech,
): TtsEngineResolver {
    val factory =
        TtsFactory { _, listener, pkg ->
            nextTts(pkg).also { if (it !== silent) listener.onInit(TextToSpeech.SUCCESS) }
        }
    return if (initTimeoutMs != null) {
        TtsEngineResolver(this, factory, catalog, initTimeoutMs, bindableEngines = { catalog.packages.toSet() })
    } else {
        TtsEngineResolver(this, factory, catalog, bindableEngines = { catalog.packages.toSet() })
    }
}

internal fun Context.sequenceTtsEngineResolver(
    enginePackage: String,
    vararg connections: TextToSpeech,
    catalog: SwitchableTtsEngineCatalog = SwitchableTtsEngineCatalog(enginePackage),
    silent: TextToSpeech? = null,
    initTimeoutMs: Long? = null,
): TtsEngineResolver {
    val next = ArrayDeque(connections.toList())
    return testTtsEngineResolver(catalog, initTimeoutMs, silent) { next.removeFirst() }
}

internal fun offlineVoice(
    name: String = "Offline",
    locale: Locale = Locale.US,
    quality: Int = 300,
    latency: Int = 100,
): Voice = Voice(name, locale, quality, latency, false, emptySet())

internal suspend fun AppReadAloud.grantTtsPlaybackTrust(locale: Locale = Locale.US) {
    val approval =
        CoroutineScope(Dispatchers.Main.immediate).async(start = CoroutineStart.UNDISPATCHED) {
            confirmTtsPlaybackTrust(locale) { true }
        }
    ttsPlaybackTrust.pending?.respond(true)
    assertTrue(approval.await())
}

internal class TestReadAloudHost(
    override var activeAccountRef: String? = "account-a",
    private val allowAutoRead: Boolean = true,
) : AppReadAloudHost {
    lateinit var readAloud: AppReadAloud
    var pager: TtsHistoryPager? = null
    var continuationsCreated = 0
    private val scopes = mutableListOf<CoroutineScope>()

    override val accountSwitchHandoff = AccountSwitchLocalSnapshotHandoff()
    override val mutationsScope = mainScope()
    override val appLockScreenVisible = false

    override fun createHistoryScope(): CoroutineScope = mainScope()

    override fun createAutoReadContinuation(): TtsAutoReadContinuation {
        if (!allowAutoRead) error("auto-read is out of scope")
        continuationsCreated += 1
        val host =
            object : TtsAutoReadContinuationHost {
                override val controller: TtsController get() = readAloud.ttsController
                override val appendDeferred = false

                override fun owns(
                    account: String,
                    group: String,
                    session: Long,
                ) = false

                override suspend fun awaitAppendReadiness() = Unit

                override suspend fun awaitTailAttachment() = Unit

                override fun allowsAppend() = false

                override suspend fun open(
                    account: String,
                    group: String,
                ): ConversationTimelineSubscriptionHandle = awaitCancellation()

                override suspend fun project(record: TimelineMessageRecordFfi): TtsSpeakableEntry? = null
            }
        return TtsAutoReadContinuation(host, CoroutineScope(StandardTestDispatcher()))
    }

    override fun historyPager(
        accountRef: String?,
        groupIdHex: String,
    ): TtsHistoryPager? = pager

    fun close() = scopes.forEach { it.cancel() }

    private fun mainScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also(scopes::add)
}

internal fun residueAccountId(label: String): String =
    label
        .hashCode()
        .toUInt()
        .toString(16)
        .padStart(8, '0')

internal fun residueAccount(
    label: String,
    signedOut: Boolean = false,
): AccountSummaryFfi {
    val id = residueAccountId(label)
    return StateRecords.accountSummary(label, id, signedOut = signedOut, running = !signedOut)
}

internal fun Context.residueAppState(
    leaving: String = "account-a",
    staying: String = "account-a2",
    initialMarmotRuntime: AppMarmotRuntime? = null,
    draftContext: Context = this,
): WhiteNoiseAppState =
    WhiteNoiseAppState(
        context = this,
        draftStore = DraftStore.forContext(draftContext),
        accountIdHexResolver = { null },
        accounts = listOf(residueAccount(leaving), residueAccount(staying)),
        activeAccountRef = leaving,
        initialMarmotRuntime = initialMarmotRuntime,
    )

internal fun marmotInterfaceProxy(
    name: String,
    onCall: (String, Array<out Any?>?) -> Any?,
): MarmotInterface =
    Proxy.newProxyInstance(
        MarmotInterface::class.java.classLoader,
        arrayOf(MarmotInterface::class.java),
    ) { proxy, method, arguments ->
        when (method.name) {
            "toString" -> name
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === arguments?.firstOrNull()
            else -> onCall(method.name, arguments)
        }
    } as MarmotInterface

@Suppress("UNCHECKED_CAST")
internal fun failMarmotSuspend(
    arguments: Array<out Any?>?,
    failure: Throwable,
): Any {
    val continuation = arguments?.lastOrNull() as? Continuation<Any?> ?: throw failure
    continuation.resumeWithException(failure)
    return COROUTINE_SUSPENDED
}

internal fun testDeviceLinkPrompt(
    id: String,
    requestedAt: ULong = 1u,
    state: DeviceLinkPromptStateFfi = DeviceLinkPromptStateFfi.Preparing,
): DeviceLinkPromptFfi = DeviceLinkPromptFfi(id, null, requestedAt, state)

internal fun testDeviceLinkSnapshot(
    vararg prompts: DeviceLinkPromptFfi,
    newDevice: NewDeviceLinkStateFfi? = null,
    stalled: Boolean = false,
    chatProgress: List<LinkChatProgressFfi> = emptyList(),
): DeviceLinkSnapshotFfi = DeviceLinkSnapshotFfi(newDevice, prompts.toList(), emptyList(), stalled, chatProgress)

internal fun chatNotificationSettings(
    muted: Boolean,
    mutedUntilMs: Long? = null,
    accountRef: String = "account",
    accountIdHex: String = "account-id",
    groupIdHex: String = "group",
    updatedAtMs: Long = 1L,
): ChatNotificationSettingsFfi {
    val result = ChatNotificationSettingsFfi(accountRef, accountIdHex, groupIdHex, muted, mutedUntilMs, updatedAtMs)
    return result
}
