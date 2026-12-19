package dev.ipf.whitenoise.android.state

import android.os.SystemClock
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Disposable in-process loopback Nostr relay for generated test identities, a Kotlin port of
 * `tools/attachment-fixture/fixture_relay.py`. It answers EVENT/REQ/CLOSE over WebSocket. Closing it
 * takes every client offline, which is how the cold-start test models a process that relaunches without
 * network.
 *
 * With [advertisedMaxLimit] set it also serves a NIP-11 page with that REQ limit, as deployed relays do. Without
 * one the relay's caps stay unknown, so MDK fences live frames whose window it cannot prove from stored history.
 */
internal class LoopbackNostrRelay(
    port: Int = 0,
    private val advertisedMaxLimit: Int? = null,
) : Closeable {
    private val server = ServerSocket(port, BACKLOG, InetAddress.getByName(LOOPBACK))
    private val lock = Any()
    private val events = LinkedHashMap<String, JSONObject>()
    private val publications = mutableListOf<JSONObject>()
    private val requests = mutableListOf<JSONObject>()
    private val clients = ConcurrentHashMap.newKeySet<Client>()
    private val clientHistory = mutableListOf<Client>()
    private val closed = AtomicBoolean(false)

    /** Parks new HTTP/WebSocket handshakes until released so a participant stays offline without 503 backoff. */
    @Volatile var connectionHold: ConnectionHold? = null

    /** Test-controlled visibility models an advertised outbox without a discovery-only package. */
    @Volatile var hiddenKinds: Set<Int> = emptySet()

    /** Hides one retained envelope so a peer receipt can be tested without an own-publication echo. */
    @Volatile var hiddenEventIds: Set<String> = emptySet()

    /** Models a relay requiring authentication instead of reporting package absence. */
    @Volatile var authRequiredKinds: Set<Int> = emptySet()

    /** Rejects signing outputs at the relay boundary without storing or broadcasting them. */
    @Volatile var rejectedPublicationKinds: Set<Int> = emptySet()

    /** Makes subsequent readback require auth after acknowledging the selected publication kinds. */
    @Volatile var authAfterPublicationKinds: Set<Int> = emptySet()

    /** Hides only the selected author's declarations while keeping other fixture accounts healthy. */
    @Volatile var hiddenAuthorsByKind: Map<Int, Set<String>> = emptyMap()

    /** Pauses a specific recipient's real package reads until the device test changes account ownership. */
    @Volatile var packageReadHold: PackageReadHold? = null

    /** Leaves queries for one kind unanswered until the hold is closed, as a relay that answers history late. */
    @Volatile var historyHold: HistoryHold? = null

    /** Holds stored and live deliveries for one Nostr `#h` group tag while other chats flow freely. */
    @Volatile var groupDeliveryHold: GroupDeliveryHold? = null

    /** Count of completed WebSocket client handshakes so fixtures can independently observe reconnects. */
    val acceptedConnections = AtomicInteger()

    /** Monotonic `elapsedRealtime()` timestamp of the latest completed WebSocket client handshake. */
    val lastConnectionAcceptedAtMillis = AtomicLong(0L)

    /** Clamps every filter's result count, as deployed strfry silently clamps REQ limits to 500. */
    @Volatile var requestLimitClamp: Int? = null

    /** Advertise comparison support for a relay which then refuses or drops the actual handshake. */
    @Volatile var advertiseComparison: Boolean = false

    /** Answers NIP-77 history comparison with NEG-ERR; when false the request goes unanswered, as without NIP-77. */
    @Volatile var refuseComparison: Boolean = false

    /** Acknowledges the next publication of one kind without storing it, until [releaseWithheld] lands it late. */
    @Volatile var withholdNextPublicationOfKind: Int? = null

    private var withheld: JSONObject? = null
    private var publishAfterRead = false
    private var partialCommit: JSONObject? = null
    private var comparedCommit: String? = null
    private val refusedComparisonCount = AtomicInteger()
    private val ignoredComparisonCount = AtomicInteger()
    private val deliveriesBySubscription = ConcurrentHashMap<String, MutableSet<String>>()

    /** The partial page is complete only after this group and second actually reached NEG-OPEN. */
    fun compared(eventId: String): Boolean = synchronized(lock) { comparedCommit == eventId }

    /** The id of the publication currently withheld, if any. */
    fun withheldEventId(): String? = synchronized(lock) { withheld?.getString("id") }

    /**
     * Stores the withheld publication as a commit that reached the relay long after it was created: queries can
     * return it, but no live subscription receives it, because its timestamp is older than their cursors.
     */
    fun releaseWithheld(
        partialUntilComparison: Boolean,
        afterHistoryRead: Boolean,
    ) {
        synchronized(lock) {
            checkNotNull(withheld) { "nothing was withheld" }
            if (afterHistoryRead) {
                check(partialUntilComparison)
                publishAfterRead = true
            } else {
                publishLateCommit(partialUntilComparison)
            }
        }
    }

    /** Called under the relay lock so a later REQ cannot overtake the commit's arrival. */
    private fun publishLateCommit(partial: Boolean) {
        val event = checkNotNull(withheld)
        withheld = null
        publishAfterRead = false
        if (partial) partialCommit = event
        events[event.getString("id")] = event
    }

    /**
     * First answer an ordinary group history read while the commit is still absent. A relay without
     * NIP-11 reveals a lower bound on its page size only on a complete reply. With only partial pages
     * MDK can get stuck comparing a single earlier event before it ever reaches the commit.
     */
    private fun publishAfterHistoryRead(
        filters: List<JSONObject>,
        returned: Int,
    ) {
        if (!publishAfterRead || returned < 2) return
        val filter = filters.singleOrNull() ?: return
        val event = checkNotNull(withheld)
        val history = listOf("limit", "until", "#h", "kinds").all(filter::has)
        if (history && !filter.has("ids") && matches(event, filter)) {
            publishLateCommit(partial = true)
        }
    }

    /** How many NIP-77 comparisons this relay refused. */
    fun refusedComparisons(): Int = refusedComparisonCount.get()

    /** How many NIP-77 comparisons this relay left unanswered. */
    fun ignoredComparisons(): Int = ignoredComparisonCount.get()

    /** Every answered query of [kind] in order, as its filters and the number of stored events it returned. */
    fun answeredQueries(kind: Int): List<Pair<List<JSONObject>, Int>> =
        synchronized(lock) {
            answeredFilters.entries
                .sortedBy { it.key.substringAfterLast('#').toLong() }
                .filter { (_, filters) ->
                    filters.any { filter ->
                        val kinds = filter.optJSONArray("kinds")
                        kinds != null && (0 until kinds.length()).any { kinds.getInt(it) == kind }
                    }
                }.map { (key, filters) -> filters to (deliveriesBySubscription[key]?.size ?: 0) }
        }

    /** The filters of every query whose stored results included [eventId], as the relay answered them. */
    fun queriesThatReturned(eventId: String): List<List<JSONObject>> =
        synchronized(lock) {
            deliveriesBySubscription
                .filterValues { eventId in it }
                .keys
                .mapNotNull { key -> answeredFilters[key]?.map { JSONObject(it.toString()) } }
        }

    private val answeredFilters = ConcurrentHashMap<String, List<JSONObject>>()
    private val queryCounter =
        java.util.concurrent.atomic
            .AtomicLong()

    /** Bounded handshake barrier; closing the hold or fixture always unblocks parked connections. */
    class ConnectionHold : Closeable {
        private val released = CountDownLatch(1)
        private val timedOut = AtomicBoolean(false)

        /** Whether any parked handshake timed out before this hold was explicitly released. */
        val hadTimeout: Boolean get() = timedOut.get()

        /** Waits until relay access is restored or the fixture closes; returns false on timeout. */
        fun awaitRelease(): Boolean =
            released.await(30, TimeUnit.SECONDS).also { releasedInTime ->
                if (!releasedInTime) timedOut.set(true)
            }

        /** Releases every parked handshake immediately. */
        override fun close() {
            released.countDown()
        }
    }

    /** Bounded network barrier; closing the fixture always releases blocked clients. */
    class PackageReadHold(
        val author: String,
    ) : Closeable {
        val observed = CountDownLatch(1)
        private val released = CountDownLatch(1)

        /** Marks an actual matching request before holding its response. */
        fun awaitRelease() {
            observed.countDown()
            check(released.await(30, TimeUnit.SECONDS)) { "Package fixture was not released" }
        }

        /** Allows held relay responses to complete after the ownership boundary has changed. */
        override fun close() {
            released.countDown()
        }
    }

    /**
     * Parks the answers to queries that ask for [kind]. A parked query gets neither stored events nor live ones,
     * the way a slow relay leaves a request open. Closing the hold answers every query its client still has open,
     * in arrival order, from what the relay stores by then.
     */
    class HistoryHold(
        val kind: Int,
    ) : Closeable {
        private val parked = LinkedHashMap<String, () -> Unit>()
        private var released = false
        private var parkedCount = 0
        private var abandonedCount = 0

        /** How many queries were parked, whether or not their client kept them open. */
        val parkedQueries: Int get() = synchronized(this) { parkedCount }

        /** How many parked queries their client closed before the answer came. */
        val abandonedQueries: Int get() = synchronized(this) { abandonedCount }

        /** Parks [answer] under [key]. Returns false once released, when the caller answers at once. */
        internal fun park(
            key: String,
            answer: () -> Unit,
        ): Boolean =
            synchronized(this) {
                if (!released) {
                    parked[key] = answer
                    parkedCount += 1
                }
                !released
            }

        /** Forgets a parked query whose client closed it. */
        internal fun abandon(key: String) {
            synchronized(this) { if (parked.remove(key) != null) abandonedCount += 1 }
        }

        /** Answers every query still parked and stops parking. */
        override fun close() {
            val answers =
                synchronized(this) {
                    released = true
                    parked.values.toList().also { parked.clear() }
                }
            answers.forEach { answer -> runCatching(answer) }
        }
    }

    /**
     * Holds stored and live events for one Nostr `#h` group tag without delaying traffic in other chats.
     * Closing the hold stamps its monotonic release time and flushes every held event to matching live subscriptions.
     */
    inner class GroupDeliveryHold(
        val kind: Int,
        val groupTag: String,
    ) : Closeable {
        private val held = LinkedHashMap<String, JSONObject>()

        @Volatile var released = false
            private set

        @Volatile var releasedAtMillis: Long = 0L
            private set

        /** Number of distinct target-chat events currently held behind the relay barrier. */
        val heldEventCount: Int get() = synchronized(this) { held.size }

        /** Whether [event] belongs to the held kind and `#h` group tag while this hold is active. */
        internal fun matchesHeld(event: JSONObject): Boolean {
            val tags = if (released || event.optInt("kind") != kind) null else event.optJSONArray("tags")
            return tags != null &&
                (0 until tags.length()).any { index ->
                    val tag = tags.optJSONArray(index)
                    tag != null && tag.length() > 1 && tag.optString(0) == "h" && tag.optString(1) == groupTag
                }
        }

        /** Records one held event while active; returns true if delivery should remain parked. */
        internal fun parkEvent(event: JSONObject): Boolean =
            synchronized(this) {
                if (released || !matchesHeld(event)) {
                    false
                } else {
                    held[event.getString("id")] = JSONObject(event.toString())
                    true
                }
            }

        /** Releases the hold, records monotonic release time, and delivers every held event to live subscribers. */
        override fun close() {
            val toDeliver =
                synchronized(this) {
                    if (released) return
                    released = true
                    releasedAtMillis = SystemClock.elapsedRealtime()
                    held.values.toList().also { held.clear() }
                }
            toDeliver.forEach { event ->
                clients.forEach { client -> runCatching { client.deliver(event) } }
            }
        }
    }

    /** Counts completed WebSocket handshakes attributed to [accountIdHex] via its kind-1059 `#p` subscription. */
    fun acceptedConnectionsFor(accountIdHex: String): Int =
        synchronized(lock) {
            clientHistory.count { accountIdHex in it.attributedAccountIds }
        }

    /** Latest handshake timestamp among connections attributed to [accountIdHex], or 0 when none observed. */
    fun lastConnectionAcceptedAtMillisFor(accountIdHex: String): Long =
        synchronized(lock) {
            clientHistory
                .filter { accountIdHex in it.attributedAccountIds }
                .maxOfOrNull { it.connectedAtMillis }
                ?: 0L
        }

    /** Counts answered queries of [kind] for `#h` [groupTag] on connections attributed to [accountIdHex]. */
    fun answeredGroupQueriesFor(
        accountIdHex: String,
        kind: Int,
        groupTag: String,
    ): Int =
        synchronized(lock) {
            clientHistory
                .filter { accountIdHex in it.attributedAccountIds }
                .sumOf { client ->
                    client.answeredGroupQueries.count { it.first == kind && it.second == groupTag }
                }
        }

    /** Counts answered queries of [kind] whose `#h` tag filter includes [groupTag]. */
    fun answeredGroupQueries(
        kind: Int,
        groupTag: String,
    ): Int =
        answeredQueries(kind).count { (filters, _) ->
            filters.any { filter ->
                val tags = filter.optJSONArray("#h") ?: return@any false
                (0 until tags.length()).any { tags.optString(it) == groupTag }
            }
        }

    /** Number of currently connected WebSocket clients on this relay. */
    fun activeClientCount(): Int = clients.size

    /** Drops every open WebSocket client without shutting down the relay, simulating a severed transport. */
    fun disconnectAllClients(): Long {
        val cutAt = SystemClock.elapsedRealtime()
        synchronized(lock) { clients.toList() }.forEach(Client::close)
        return cutAt
    }

    /** Records every publication attempt, including repeated sends with the same event ID. */
    fun publicationAttempts(kind: Int): List<JSONObject> =
        synchronized(lock) {
            publications.filter { it.optInt("kind") == kind }.map { JSONObject(it.toString()) }
        }

    /** Returns requested filters so tests can attribute discovery work to a particular recipient. */
    fun recordedRequests(): List<JSONObject> = synchronized(lock) { requests.map { JSONObject(it.toString()) } }

    /** Counts live deliveries per kind, across every client and subscription. */
    val liveDeliveries = ConcurrentHashMap<Int, AtomicInteger>()

    /** Counts exact kind reads so recovery tests can prove the actual route used. */
    val kindReads = ConcurrentHashMap<Int, java.util.concurrent.atomic.AtomicInteger>()

    /** Installs already signed public fixture records without recording an outbound app publication. */
    fun seedEvents(records: List<JSONObject>) {
        synchronized(lock) {
            records.forEach { event -> events[event.getString("id")] = JSONObject(event.toString()) }
        }
    }

    /** Returns immutable copies of fixture events without exposing user-owned storage. */
    fun recordedEvents(kind: Int): List<JSONObject> =
        synchronized(lock) {
            events.values.filter { it.optInt("kind") == kind }.map { JSONObject(it.toString()) }
        }

    /** The relay's WebSocket endpoint. */
    val url: String = "ws://$LOOPBACK:${server.localPort}"

    init {
        thread(name = "loopback-relay-accept", isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(name = "loopback-relay-client", isDaemon = true) { serve(socket) }
            }
        }
    }

    /** Keeps query and live-delivery visibility identical for controlled negative fixtures. */
    private fun visible(event: JSONObject): Boolean {
        val heldByGroup = groupDeliveryHold?.parkEvent(event) == true
        return !heldByGroup &&
            event.optInt("kind") !in hiddenKinds &&
            event.optString("id") !in hiddenEventIds &&
            event.optString("pubkey") !in hiddenAuthorsByKind[event.optInt("kind")].orEmpty()
    }

    /** Stops accepting and drops every open connection. */
    override fun close() {
        val activeClients =
            synchronized(lock) {
                closed.set(true)
                clients.toList().also { clients.clear() }
            }
        runCatching { server.close() }
        connectionHold?.close()
        packageReadHold?.close()
        groupDeliveryHold?.close()
        activeClients.forEach(Client::close)
    }

    /**
     * Upgrades one accepted connection to the WebSocket relay, answers a NIP-11 request when a limit is advertised,
     * or rejects any other plain HTTP request.
     */
    private fun serve(socket: Socket) {
        socket.use {
            val input = DataInputStream(socket.getInputStream().buffered())
            val output = socket.getOutputStream()
            input.readHttpLine() ?: return
            val headers = generateSequence { input.readHttpLine()?.takeIf(String::isNotEmpty) }.toList()
            val released = connectionHold?.awaitRelease() ?: true
            if (!released || closed.get() || server.isClosed) return
            val key = headers.headerValue("sec-websocket-key")
            val limit = if (advertiseComparison) requestLimitClamp else advertisedMaxLimit
            val info = limit?.takeIf { headers.headerValue("accept")?.contains(NIP11_TYPE) == true }
            when {
                key != null -> Client(socket, input, output).run(key)
                info != null -> output.write(relayInformation(info))
                else -> output.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".toByteArray())
            }
        }
    }

    /** A NIP-11 response with the REQ limit and optional NIP-77 capability. */
    private fun relayInformation(maxLimit: Int): ByteArray {
        val body =
            JSONObject()
                .put("supported_nips", if (advertiseComparison) JSONArray().put(77) else JSONArray())
                .put("limitation", JSONObject().put("max_limit", maxLimit))
                .toString()
                .toByteArray()
        val head =
            "HTTP/1.1 200 OK\r\nContent-Type: $NIP11_TYPE\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
        return head.toByteArray() + body
    }

    /** One upgraded WebSocket connection with its own subscriptions. */
    private inner class Client(
        private val socket: Socket,
        private val input: DataInputStream,
        private val output: OutputStream,
    ) : Closeable {
        private val subscriptions = ConcurrentHashMap<String, List<JSONObject>>()
        val attributedAccountIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val answeredGroupQueries = mutableListOf<Pair<Int, String>>()

        @Volatile var connectedAtMillis: Long = 0L
            private set

        /** Completes the handshake, then handles frames until the peer closes. */
        fun run(key: String) {
            val registered =
                synchronized(lock) {
                    if (closed.get()) {
                        false
                    } else {
                        clients += this
                        true
                    }
                }
            if (!registered) {
                close()
                return
            }
            try {
                val accept = MessageDigest.getInstance("SHA-1").digest((key + WEBSOCKET_GUID).toByteArray())
                output.write(
                    (
                        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                            "Sec-WebSocket-Accept: ${Base64.encodeToString(accept, Base64.NO_WRAP)}\r\n\r\n"
                    ).toByteArray(),
                )
                output.flush()
                val now = SystemClock.elapsedRealtime()
                connectedAtMillis = now
                val keepOpen =
                    synchronized(lock) {
                        if (closed.get()) {
                            false
                        } else {
                            clientHistory += this
                            true
                        }
                    }
                if (!keepOpen) return
                lastConnectionAcceptedAtMillis.set(now)
                acceptedConnections.incrementAndGet()
                readFrames()
            } catch (_: IOException) {
                // A closed relay or client ends this connection.
            } finally {
                synchronized(lock) { clients -= this }
            }
        }

        /** Reads masked client frames, answering pings and dispatching text messages. */
        private fun readFrames() {
            while (true) {
                val first = input.readUnsignedByte()
                val second = input.readUnsignedByte()
                val size =
                    when (val length = second and LENGTH_MASK) {
                        LENGTH_16 -> input.readUnsignedShort().toLong()
                        LENGTH_64 -> input.readLong()
                        else -> length.toLong()
                    }
                check(size in 0..MAX_FRAME) { "fixture frame too large" }
                val mask = ByteArray(MASK_BYTES).also(input::readFully)
                val body = ByteArray(size.toInt()).also(input::readFully)
                body.indices.forEach { body[it] = (body[it].toInt() xor mask[it % MASK_BYTES].toInt()).toByte() }
                when (first and OPCODE_MASK) {
                    OPCODE_CLOSE -> return send(ByteArray(0), OPCODE_CLOSE)
                    OPCODE_PING -> send(body, OPCODE_PONG)
                    OPCODE_TEXT -> handle(JSONArray(String(body)))
                }
            }
        }

        /** Handles EVENT, REQ, NEG-OPEN and CLOSE. */
        private fun handle(message: JSONArray) {
            when (message.getString(0)) {
                "EVENT" -> handleEvent(message)
                "REQ" -> handleRequest(message)
                "NEG-OPEN" -> handleComparison(message)
                "CLOSE" -> handleClose(message.getString(1))
            }
        }

        /** Ends a subscription, including one whose answer is still parked. */
        private fun handleClose(id: String) {
            subscriptions.remove(id)
            historyHold?.abandon(holdKey(id))
        }

        /** Names one of this connection's queries to a [HistoryHold]. */
        private fun holdKey(id: String): String = "${System.identityHashCode(this)}:$id"

        /** Refuses a NIP-77 comparison with NEG-ERR, or ignores it as a relay without NIP-77 does. */
        private fun handleComparison(message: JSONArray) {
            synchronized(lock) {
                val event = partialCommit
                val filter = message.optJSONObject(2)
                if (event != null && filter != null && comparesCommit(event, filter)) {
                    comparedCommit = event.getString("id")
                    partialCommit = null
                }
            }
            if (refuseComparison) {
                refusedComparisonCount.incrementAndGet()
                sendJson(JSONArray().put("NEG-ERR").put(message.getString(1)).put("blocked: comparison unsupported"))
            } else {
                ignoredComparisonCount.incrementAndGet()
            }
        }

        /** Stores and broadcasts an accepted publication, or withholds it to land late, then acknowledges it. */
        private fun handleEvent(message: JSONArray) {
            val event = message.getJSONObject(1)
            val accepted = event.getInt("kind") !in rejectedPublicationKinds
            synchronized(lock) {
                publications += JSONObject(event.toString())
                if (accepted && withholdNextPublicationOfKind == event.getInt("kind")) {
                    // Acknowledged like a relay that will store it eventually; nobody can see it yet.
                    withholdNextPublicationOfKind = null
                    withheld = JSONObject(event.toString())
                } else if (accepted && withheld?.getString("id") != event.getString("id")) {
                    if (event.getInt("kind") in authAfterPublicationKinds) {
                        authRequiredKinds += event.getInt("kind")
                    }
                    events[event.getString("id")] = event
                    clients.forEach { client -> runCatching { client.deliver(event) } }
                }
            }
            sendJson(
                JSONArray()
                    .put("OK")
                    .put(event.getString("id"))
                    .put(accepted)
                    .put(if (accepted) "" else "blocked: controlled fixture rejection"),
            )
        }

        /** Records a query, attributes kind-1059 `#p` subscriptions to their account, then answers or parks. */
        private fun handleRequest(message: JSONArray) {
            val id = message.getString(1)
            val filters = (2 until message.length()).map(message::getJSONObject)
            recordAccountAttribution(filters)
            synchronized(lock) { requests += filters.map { JSONObject(it.toString()) } }
            holdPackageRead(filters)
            val hold = historyHold
            val held = hold != null && filters.any { it.asksForKind(hold.kind) }
            if (held && checkNotNull(hold).park(holdKey(id)) { answer(id, filters) }) return
            answer(id, filters)
        }

        /** Attributes this WebSocket client to any account whose kind-1059 inbox `#p` filter it subscribes to. */
        private fun recordAccountAttribution(filters: List<JSONObject>) {
            filters.forEach { filter ->
                if (filter.asksForKind(GIFT_WRAP_KIND)) {
                    val pubkeys = filter.optJSONArray("#p") ?: return@forEach
                    for (index in 0 until pubkeys.length()) {
                        pubkeys.optString(index).takeIf(String::isNotBlank)?.let(attributedAccountIds::add)
                    }
                }
            }
        }

        /** Whether this filter names [kind]. */
        private fun JSONObject.asksForKind(kind: Int): Boolean {
            val kinds = optJSONArray("kinds") ?: return false
            return (0 until kinds.length()).any { kinds.getInt(it) == kind }
        }

        /** Sends a query's stored events and EOSE, then keeps it open for live ones. */
        private fun answer(
            id: String,
            filters: List<JSONObject>,
        ) {
            if (filters.any { filter ->
                    val kinds = filter.optJSONArray("kinds")
                    kinds != null && (0 until kinds.length()).any { kinds.getInt(it) in authRequiredKinds }
                }
            ) {
                sendJson(JSONArray().put("AUTH").put("isolated-fixture-challenge"))
                sendJson(JSONArray().put("CLOSED").put(id).put("auth-required: fixture access denied"))
                return
            }
            filters.forEach { filter ->
                val kinds = filter.optJSONArray("kinds")
                if (kinds != null) {
                    for (index in 0 until kinds.length()) {
                        kindReads
                            .computeIfAbsent(kinds.getInt(index)) {
                                java.util.concurrent.atomic
                                    .AtomicInteger()
                            }.incrementAndGet()
                    }
                }
            }
            synchronized(lock) {
                subscriptions[id] = filters
                val query = "$id#${queryCounter.incrementAndGet()}"
                answeredFilters[query] = filters.map { JSONObject(it.toString()) }
                val answered = deliveriesBySubscription.getOrPut(query) { ConcurrentHashMap.newKeySet() }
                val pending = partialCommit?.getString("id")
                var partial = false
                stored(filters).forEach {
                    if (it.getString("id") == pending) {
                        partial = true
                        return@forEach
                    }
                    answered += it.getString("id")
                    sendJson(JSONArray().put("EVENT").put(id).put(it))
                }
                // NIP-67: an incomplete page must not count as proof that the whole window was read.
                val end = JSONArray().put("EOSE").put(id)
                if (partial) end.put(JSONArray().put("more"))
                sendJson(end)
                filters.forEach { filter ->
                    val kinds = filter.optJSONArray("kinds") ?: return@forEach
                    val tags = filter.optJSONArray("#h") ?: return@forEach
                    for (k in 0 until kinds.length()) {
                        val kind = kinds.getInt(k)
                        for (t in 0 until tags.length()) {
                            answeredGroupQueries += kind to tags.optString(t)
                        }
                    }
                }
                publishAfterHistoryRead(filters, answered.size)
            }
        }

        /** Holds only the intended author and kind, leaving other accounts and relay operations responsive. */
        private fun holdPackageRead(filters: List<JSONObject>) {
            val hold = packageReadHold ?: return
            val matches =
                filters.any { filter ->
                    val kinds = filter.optJSONArray("kinds") ?: JSONArray()
                    val authors = filter.optJSONArray("authors") ?: JSONArray()
                    (0 until kinds.length()).any { kinds.getInt(it) == 30443 } &&
                        (0 until authors.length()).any { authors.getString(it) == hold.author }
                }
            if (matches) hold.awaitRelease()
        }

        /**
         * Stored events matching any filter, newest first and within each filter's limit, the advertised NIP-11
         * maximum and any stricter test clamp.
         */
        private fun stored(filters: List<JSONObject>): Collection<JSONObject> {
            val newestFirst = events.values.sortedByDescending { it.optLong("created_at") }
            val selected = LinkedHashMap<String, JSONObject>()
            filters.forEach { filter ->
                val limit =
                    listOfNotNull(filter.optInt("limit", Int.MAX_VALUE), advertisedMaxLimit, requestLimitClamp).min()
                newestFirst
                    .filter { visible(it) && matches(it, filter) }
                    .take(limit)
                    .forEach { selected[it.getString("id")] = it }
            }
            return selected.values
        }

        /** Pushes a newly accepted event to each matching live subscription. */
        fun deliver(event: JSONObject) {
            if (!visible(event)) return
            subscriptions.forEach { (id, filters) ->
                if (filters.any { matches(event, it) }) {
                    liveDeliveries.computeIfAbsent(event.optInt("kind")) { AtomicInteger() }.incrementAndGet()
                    sendJson(JSONArray().put("EVENT").put(id).put(event))
                }
            }
        }

        /** Sends one JSON text frame. */
        private fun sendJson(value: JSONArray) = send(value.toString().toByteArray(), OPCODE_TEXT)

        /** Serializes writes so live events never interleave with subscription replies. */
        private fun send(
            body: ByteArray,
            opcode: Int,
        ) {
            val frame = ByteArrayOutputStream()
            frame.write(FIN or opcode)
            when {
                body.size < LENGTH_16 -> frame.write(body.size)
                body.size <= UShort.MAX_VALUE.toInt() -> {
                    frame.write(LENGTH_16)
                    frame.write(body.size shr Byte.SIZE_BITS)
                    frame.write(body.size and BYTE_MASK)
                }
                else -> {
                    frame.write(LENGTH_64)
                    (Long.SIZE_BYTES - 1 downTo 0).forEach { frame.write((body.size.toLong() shr (it * 8)).toInt()) }
                }
            }
            frame.write(body)
            synchronized(this) {
                output.write(frame.toByteArray())
                output.flush()
            }
        }

        /** Drops the connection. */
        override fun close() {
            runCatching { socket.close() }
        }
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val BACKLOG = 16
        const val WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val NIP11_TYPE = "application/nostr+json"
        const val MAX_FRAME = 2L * 1024 * 1024
        const val MASK_BYTES = 4
        const val FIN = 0x80
        const val OPCODE_MASK = 0x0f
        const val OPCODE_TEXT = 1
        const val OPCODE_CLOSE = 8
        const val OPCODE_PING = 9
        const val OPCODE_PONG = 10
        const val LENGTH_MASK = 0x7f
        const val LENGTH_16 = 126
        const val LENGTH_64 = 127
        const val BYTE_MASK = 0xff
        const val GIFT_WRAP_KIND = 1059

        /** A comparison for another account, route, or larger interval cannot satisfy the gap probe. */
        fun comparesCommit(
            event: JSONObject,
            filter: JSONObject,
        ): Boolean {
            val timestamp = event.getLong("created_at")
            return filter.has("#h") &&
                filter.has("kinds") &&
                filter.optLong("since", -1L) == timestamp &&
                filter.optLong("until", -1L) == timestamp &&
                matches(event, filter)
        }

        /** Applies the Nostr filter fields generated identities use, as `fixture_relay.py` does. */
        @Suppress("ReturnCount")
        fun matches(
            event: JSONObject,
            filter: JSONObject,
        ): Boolean {
            val scalar = mapOf("ids" to "id", "authors" to "pubkey", "kinds" to "kind")
            for ((field, eventField) in scalar) {
                val allowed = filter.optJSONArray(field) ?: continue
                val value = event.opt(eventField)?.toString()
                if ((0 until allowed.length()).none { allowed.get(it).toString() == value }) return false
            }
            val createdAt = event.optLong("created_at")
            if (createdAt < filter.optLong("since", 0L) || createdAt > filter.optLong("until", Long.MAX_VALUE)) {
                return false
            }
            return filter.keys().asSequence().filter { it.startsWith("#") }.all { key ->
                val values = filter.getJSONArray(key).let { array -> (0 until array.length()).map(array::getString) }
                val tags = event.optJSONArray("tags") ?: JSONArray()
                (0 until tags.length()).map(tags::getJSONArray).any { tag ->
                    tag.length() > 1 && tag.getString(0) == key.drop(1) && tag.getString(1) in values
                }
            }
        }

        /** Reads one CRLF-terminated header line, or null at end of stream. */
        fun DataInputStream.readHttpLine(): String? {
            val line = StringBuilder()
            while (true) {
                val next = read()
                if (next < 0) return line.takeIf { it.isNotEmpty() }?.toString()
                if (next == '\n'.code) return line.toString().trimEnd('\r')
                line.append(next.toChar())
            }
        }

        /** Case-insensitive header lookup. */
        fun List<String>.headerValue(name: String): String? =
            firstNotNullOfOrNull { header ->
                header.substringBefore(':').trim().takeIf { it.equals(name, ignoreCase = true) }?.let {
                    header.substringAfter(':').trim()
                }
            }
    }
}
