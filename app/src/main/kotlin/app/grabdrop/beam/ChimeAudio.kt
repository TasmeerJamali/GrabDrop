package app.grabdrop.beam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import app.grabdrop.BuildConfig
import app.grabdrop.core.beam.Chime
import kotlin.math.max
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

private const val TAG = "GrabDropChime"

/**
 * Debug builds only: what an end-to-end test sets in place of sound and chance, since an emulator hears
 * nothing. [heard] carries chimes as if the microphone heard them; [secret] is the one-time key a
 * catching phone uses (so the test can wrap a key for it).
 */
object DebugBeam {
    val heard = MutableSharedFlow<Chime.Message>(extraBufferCapacity = 32)
    @Volatile var secret: ByteArray? = null
}

/** Plays the beam's answers by sound: the catching phone's side of the way back. */
object ChimeSpeaker {
    /** One chime at a time: answers queue up rather than talk over each other. */
    private val queue = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "grabdrop-chime").apply { isDaemon = true } }

    /**
     * Plays [messages] one after another (a short pause between) in [band], off the main thread. The
     * future completes once they have played (or failed to), so a caller can watch what the other phone
     * did next.
     */
    fun play(context: Context, vararg messages: Chime.Message, band: Chime.Band = Chime.Band.AUDIBLE): java.util.concurrent.Future<*> {
        val app = context.applicationContext
        return queue.submit(Runnable {
            try {
                val rate = app.getSystemService(AudioManager::class.java)?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48_000
                val gap = rate / 5
                val parts = messages.map { Chime.encode(it, rate, band) }
                val pcm = ShortArray(parts.sumOf { it.size + gap })
                var at = 0
                for (p in parts) {
                    p.copyInto(pcm, at)
                    at += p.size + gap
                }
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build(),
                    )
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(pcm.size * 2)
                    .build()
                try {
                    track.write(pcm, 0, pcm.size)
                    track.play()
                    Thread.sleep(pcm.size * 1000L / rate + 150)
                    track.stop()
                } finally {
                    track.release()
                }
                if (BuildConfig.DEBUG) Log.d(TAG, "played ${messages.joinToString { "${it.kind} ${it.stream}" }} at $rate Hz, ${band.name.lowercase()}")
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) Log.w(TAG, "chime not played: $e")
            }
        })
    }
}

/**
 * Listens for the beam's answers on the microphone while this phone beams: nothing is recorded or
 * kept, each 20 ms of sound goes through the chime detector and is dropped. Needs RECORD_AUDIO; without
 * it the beam simply runs until the person taps Done.
 */
class ChimeEar(context: Context) {
    private val app = context.applicationContext

    /** One listening, with its own flag: an old thread finishing never stops a new one. */
    private class Session {
        @Volatile var running = true
    }

    private var session: Session? = null
    private var thread: Thread? = null
    private val _heard = MutableSharedFlow<Chime.Message>(extraBufferCapacity = 16)
    val heard: SharedFlow<Chime.Message> = _heard.asSharedFlow()

    fun allowed(): Boolean = ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Starts listening (again, after an error); false if the microphone may not be used. */
    fun start(): Boolean {
        if (!allowed()) return false
        if (session?.running == true) return true
        val s = Session()
        session = s
        thread = Thread({ listen(s) }, "grabdrop-ear").also { it.start() }
        return true
    }

    fun stop() {
        session?.running = false
        session = null
        // Reads come in 20 ms pieces, so the thread ends at once; never long on the main thread.
        thread?.join(150)
        thread = null
    }

    private fun listen(s: Session) {
        val opened = open()
        if (opened == null) {
            s.running = false
            if (BuildConfig.DEBUG) Log.w(TAG, "no microphone could be opened")
            return
        }
        val (record, rate) = opened
        // Both bands: the catching phone answers above hearing first, and audibly when that went unheard.
        val listeners = Chime.Band.entries.map { Chime.Listener(rate, band = it) }
        val buf = ShortArray(rate / 50)
        try {
            record.startRecording()
            if (BuildConfig.DEBUG) Log.d(TAG, "listening at $rate Hz")
            while (s.running) {
                val n = record.read(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                for (listener in listeners) for (m in listener.feed(buf, 0, n)) {
                    if (BuildConfig.DEBUG) Log.d(TAG, "heard ${m.kind} ${m.stream} ${m.extra} (${listener.band.name.lowercase()})")
                    _heard.tryEmit(m)
                }
            }
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) Log.w(TAG, "listening stopped: $e")
        } finally {
            s.running = false
            try {
                record.stop()
            } catch (e: Exception) {
                // Never started.
            }
            record.release()
        }
    }

    /** The plainest microphone path first: noise suppression and gain control would bend the tones. */
    @SuppressLint("MissingPermission")
    private fun open(): Pair<AudioRecord, Int>? {
        val am = app.getSystemService(AudioManager::class.java)
        val sources = buildList {
            if (am?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true") add(MediaRecorder.AudioSource.UNPROCESSED)
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            add(MediaRecorder.AudioSource.MIC)
        }
        for (rate in listOf(48_000, 44_100)) for (source in sources) {
            val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) continue
            try {
                val record = AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, rate))
                if (record.state == AudioRecord.STATE_INITIALIZED) return record to rate
                record.release()
            } catch (e: Exception) {
                // Try the next source or rate.
            }
        }
        return null
    }
}
