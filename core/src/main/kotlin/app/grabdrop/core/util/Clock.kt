package app.grabdrop.core.util

/** A millisecond time source. The monotonic clock never jumps when the wall clock is changed. */
fun interface Clock {
    fun millis(): Long

    companion object {
        val MONOTONIC: Clock = Clock { System.nanoTime() / 1_000_000L }
        val WALL: Clock = Clock { System.currentTimeMillis() }
    }
}

/** A clock that only moves when a test tells it to. */
class ManualClock(private var now: Long = 0L) : Clock {
    @Synchronized
    override fun millis(): Long = now

    @Synchronized
    fun advance(ms: Long) {
        require(ms >= 0) { "time cannot move backwards" }
        now += ms
    }

    @Synchronized
    fun set(ms: Long) {
        now = ms
    }
}
