package app.grabdrop.cli

import app.grabdrop.core.beam.Chime
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.TargetDataLine

/**
 * The beam's way back on a computer: chimes played on its speakers, and heard on its microphone (each
 * piece of sound goes through the detector and is dropped; nothing is recorded or kept).
 */
internal object DesktopSound {
    private const val RATE = 48_000

    /** Plays [messages] one after another; false if there is no speaker to play on. */
    fun play(vararg messages: Chime.Message): Boolean {
        val gap = RATE / 5
        val parts = messages.map { Chime.encode(it, RATE) }
        val bytes = ByteArray(parts.sumOf { (it.size + gap) * 2 })
        var at = 0
        for (p in parts) {
            for (s in p) {
                bytes[at++] = s.toInt().toByte()
                bytes[at++] = (s.toInt() shr 8).toByte()
            }
            at += gap * 2
        }
        return try {
            val format = AudioFormat(RATE.toFloat(), 16, 1, true, false)
            val line = AudioSystem.getSourceDataLine(format)
            line.open(format)
            line.start()
            try {
                // Write in ~40 ms chunks so an urgent CAUGHT chime can interrupt a queued KEY batch cleanly.
                val chunk = (RATE / 25) * 2
                var off = 0
                while (off < bytes.size) {
                    if (Thread.currentThread().isInterrupted) {
                        line.stop()
                        line.flush()
                        return false
                    }
                    val n = minOf(chunk, bytes.size - off)
                    line.write(bytes, off, n)
                    off += n
                }
                line.drain()
                true
            } finally {
                line.stop()
                line.close()
            }
        } catch (e: Exception) {
            false
        }
    }

    /** A microphone being listened to; [stop] ends it. */
    class Ear internal constructor(private val line: TargetDataLine, private val thread: Thread) {
        @Volatile internal var running = true

        fun stop() {
            running = false
            line.stop()
            line.close()
            thread.join(1_000)
        }
    }

    /** Listens on the default microphone, calling [onMessage] (on its own thread) per chime heard; null if none can open. */
    fun listen(onMessage: (Chime.Message) -> Unit): Ear? {
        for (rate in listOf(48_000, 44_100)) {
            val format = AudioFormat(rate.toFloat(), 16, 1, true, false)
            val line = try {
                AudioSystem.getTargetDataLine(format).apply { open(format, rate) }
            } catch (e: Exception) {
                continue
            }
            lateinit var ear: Ear
            val thread = Thread({
                // Both bands: a phone answers above hearing first, and audibly when that went unheard.
                val listeners = Chime.Band.entries.map { Chime.Listener(rate, band = it) }
                val buf = ByteArray(rate / 50 * 2)
                val pcm = ShortArray(buf.size / 2)
                try {
                    line.start()
                    while (ear.running) {
                        val n = line.read(buf, 0, buf.size)
                        if (n <= 0) continue
                        for (i in 0 until n / 2) pcm[i] = ((buf[2 * i].toInt() and 0xff) or (buf[2 * i + 1].toInt() shl 8)).toShort()
                        for (listener in listeners) for (m in listener.feed(pcm, 0, n / 2)) onMessage(m)
                    }
                } catch (e: Exception) {
                    // The line closed under us: stopping.
                }
            }, "grabdrop-ear").apply { isDaemon = true }
            ear = Ear(line, thread)
            thread.start()
            return ear
        }
        return null
    }
}
