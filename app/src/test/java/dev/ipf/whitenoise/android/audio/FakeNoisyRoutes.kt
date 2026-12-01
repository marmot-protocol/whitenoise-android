package dev.ipf.whitenoise.android.audio

/** Headphone-disconnect source whose open registrations a test can count and fire. */
internal class FakeNoisyRoutes : NoisyAudioRouteRegistrar {
    private val active = LinkedHashMap<Any, () -> Unit>()

    val listeners: Int
        @Synchronized get() = active.size

    /** Every registration ever opened, so a test can tell a kept listener from a closed and reopened one. */
    var registrations = 0
        @Synchronized get
        private set

    /** Opens a registration that [disconnect] reaches until it is closed. */
    @Synchronized
    override fun register(onNoisy: () -> Unit): AutoCloseable {
        registrations += 1
        val token = Any()
        active[token] = onNoisy
        return AutoCloseable { synchronized(this) { active.remove(token) } }
    }

    /** Delivers the platform signal to every registration open at the moment of the disconnect. */
    fun disconnect() = synchronized(this) { active.values.toList() }.forEach { it() }
}
