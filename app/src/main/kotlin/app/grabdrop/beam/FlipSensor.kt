package app.grabdrop.beam

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Face down for a moment: the screen toward the floor. The pour that starts a beam: turn the phone over
 * the other one and its screen beams into that phone's camera. Pure (readings in, answer out), so the
 * thresholds are tested without a phone.
 *
 * [reading] takes the acceleration along the axis out of the screen, in m/s²: about +9.8 lying face up,
 * about -9.8 face down. Face down after [holdMs] below [DOWN]; face up again once above [UP] (the gap
 * keeps a hand's wobble from flipping it back and forth).
 */
class FaceDown(private val holdMs: Long = 400) {
    private var downSince = -1L
    var down = false
        private set

    fun reading(z: Float, nowMs: Long): Boolean {
        when {
            z < DOWN -> {
                if (downSince < 0) downSince = nowMs
                if (nowMs - downSince >= holdMs) down = true
            }
            z > UP -> {
                downSince = -1
                down = false
            }
        }
        return down
    }

    companion object {
        const val DOWN = -7.5f
        const val UP = -4f
    }
}

/** The accelerometer through [FaceDown], only while something could be poured (no permission needed). */
class FlipSensor(context: Context) : SensorEventListener {
    private val manager = context.applicationContext.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? = manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private var detector = FaceDown()
    private var listening = false
    private val _faceDown = MutableStateFlow(false)
    val faceDown: StateFlow<Boolean> = _faceDown.asStateFlow()

    fun start() {
        if (listening || sensor == null) return
        listening = true
        detector = FaceDown()
        manager?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
    }

    fun stop() {
        if (!listening) return
        listening = false
        manager?.unregisterListener(this)
        _faceDown.value = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        _faceDown.value = detector.reading(event.values[2], SystemClock.elapsedRealtime())
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
