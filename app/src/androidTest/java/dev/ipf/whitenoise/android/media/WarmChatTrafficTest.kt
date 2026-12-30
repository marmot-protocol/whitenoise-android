package dev.ipf.whitenoise.android.media

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.TrafficStats
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.GroupMemberSnapshot
import dev.ipf.whitenoise.android.state.downloadAttachmentPlaintextSource
import dev.ipf.whitenoise.android.state.hasNativeAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** Host-driven traffic windows. Run only on the isolated, offline measurement package. */
@RunWith(AndroidJUnit4::class)
class WarmChatTrafficTest {
    /** Receive one synthetic image, then reopen the very same chat in the same runtime. */
    @Test
    fun reopenRetainedImage() =
        runBlocking {
            val args = InstrumentationRegistry.getArguments()
            assumeTrue(args.getString("fixtureTrafficSession") != null)
            check(BuildConfig.MARMOT_SOURCE_SHA == args.getString("fixtureMdkSha"))
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            check(context.packageName == "dev.ipf.whitenoise.android.medialatency")
            val token = requireNotNull(args.getString("fixtureTrafficSession"))
            require(Regex("[a-f0-9]{32}").matches(token))
            val markers = File(context.cacheDir, token)
            val blob = requireNotNull(args.getString("fixtureBlobPort")).toInt()
            val relay = requireNotNull(args.getString("fixtureRelayPort")).toInt()
            val manager = requireNotNull(context.getSystemService(ConnectivityManager::class.java))
            val connected = AtomicBoolean()
            val callback =
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        connected.set(true)
                    }
                }
            check(manager.activeNetwork == null)
            manager.registerDefaultNetworkCallback(callback)
            try {
                check(markers.mkdir())
                check(manager.activeNetwork == null)
                runOffline(context, markers, blob, relay)
                check(!connected.get() && manager.activeNetwork == null)
            } finally {
                manager.unregisterNetworkCallback(callback)
                markers.deleteRecursively()
            }
        }

    /** The only allowed destinations are the two host-owned loopback fixtures. */
    private suspend fun runOffline(
        context: Context,
        markers: File,
        blob: Int,
        relay: Int,
    ) {
        MarmotAndroid.initialize(context)
        val root = File(markers, "runtime").apply { check(mkdir()) }
        val relays = listOf("ws://127.0.0.1:$relay")
        val runtime = FixtureSession.openMarmot(root, relays, blob)
        val session = FixtureSession(context, root, runtime, relays, blob)
        try {
            runtime.start()
            withTimeout(180_000L) { measure(session, markers) }
        } finally {
            session.close(preserve = false)
        }
    }

    /** Withdraw the synthetic sender before the first marker so its subscriptions cannot pollute the receiver. */
    private suspend fun measure(
        session: FixtureSession,
        markers: File,
    ) {
        val peers = session.createPeers()
        val sender = peers.sender
        val receiver = peers.receiver
        val group = peers.group
        val image = FixtureMediaAssets.jpeg(37L)
        val items = listOf(FixtureMediaAssets.attachment(image, "image/jpeg", "traffic.jpg", "1280x960"))
        val engine = session.marmot
        val sent =
            sendAndroidFixtureMedia(session.context, session.root, engine, sender, group, session.blobPort, items)
        val request = MediaLifecycleAttachmentProbe.projectRequests(engine, receiver, group, sent.references).single()
        val reference = sent.references.single()
        val id = sent.messageIdHex
        engine.signOut(sender.label, false)
        val state = session.state(receiver.label)
        val details = engine.groupDetails(receiver.label, group)
        val members = GroupMemberSnapshot(engine.groupMembers(receiver.label, group))
        check(!state.hasNativeAttachment(request))
        signal(markers, "ready", JSONObject().put("imageBytes", image.size))
        for (phase in listOf("cold", "warm")) {
            awaitHost(markers, phase)
            val start = sample()
            val controller =
                withContext(Dispatchers.Main.immediate) {
                    ConversationController(state, details.group, members).also { it.start() }
                }
            try {
                while (!withContext(Dispatchers.Main.immediate) { controller.retainsTimelineRecord(id) }) {
                    delay(25L)
                }
                if (phase == "warm") check(state.hasNativeAttachment(request))
                state
                    .downloadAttachmentPlaintextSource(request, reference, persistInteractiveIntent = false)
                    .use { assertArrayEquals(image, it.toByteArray()) }
                check(state.hasNativeAttachment(request))
                signal(markers, "$phase-loaded", JSONObject().put("exact", true))
                awaitHost(markers, "$phase-stop")
            } finally {
                withContext(Dispatchers.Main.immediate) { controller.onCleared() }
            }
            signal(markers, "$phase-done", JSONObject().put("start", start).put("end", sample()))
        }
        awaitHost(markers, "finish")
    }

    /** Capture counters for the app's own UID. Negative values must survive for host validation. */
    private fun sample(): JSONObject =
        JSONObject()
            .put("ms", SystemClock.elapsedRealtime())
            .put("rx", TrafficStats.getUidRxBytes(Process.myUid()))
            .put("tx", TrafficStats.getUidTxBytes(Process.myUid()))

    /** Separate host commands from UID traffic by using app-private files instead of a control socket. */
    private suspend fun awaitHost(
        markers: File,
        phase: String,
    ) {
        while (!File(markers, phase).isFile) delay(25L)
    }

    /** Publish a complete JSON sample atomically before the host closes each window. */
    private fun signal(
        markers: File,
        name: String,
        value: JSONObject,
    ) {
        val file = File(markers, "$name.tmp")
        file.writeText(value.toString())
        check(file.renameTo(File(markers, name)))
    }
}
