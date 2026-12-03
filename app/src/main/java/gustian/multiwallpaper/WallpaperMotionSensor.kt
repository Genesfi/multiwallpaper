package gustian.multiwallpaper

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Encapsulated Accelerometer Motion Sensor for MultiWallpaper.
 * Handles shake detection, debounce, and parallax roll/pitch smoothing with dead-zone filtering.
 * Eliminates sensor polling overhead and decoupled from the main wallpaper service.
 */
class WallpaperMotionSensor(
    context: Context,
    private val onShake: () -> Unit,
    private val onParallaxUpdate: (roll: Float, pitch: Float) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

    var shakeEnabled = false
    var shakeThreshold = 13.0f
    var parallaxEnabled = false
    var smoothingFactor = 0.1f
    var deadZoneThreshold = 0.05f

    var currentRoll = 0f
        private set
    var currentPitch = 0f
        private set

    private var lastShakeTime = 0L
    private var isRegistered = false

    fun register() {
        if (!isRegistered && accelerometer != null && (shakeEnabled || parallaxEnabled)) {
            sensorManager?.registerListener(this, accelerometer, SensorManager.SENSOR_DELAY_UI)
            isRegistered = true
        }
    }

    fun unregister() {
        if (isRegistered) {
            sensorManager?.unregisterListener(this)
            isRegistered = false
        }
    }

    fun updateSettings(
        shake: Boolean,
        shakeThresh: Float,
        parallax: Boolean,
        smoothing: Float,
        deadZone: Float
    ) {
        shakeEnabled = shake
        shakeThreshold = shakeThresh
        parallaxEnabled = parallax
        smoothingFactor = smoothing
        deadZoneThreshold = deadZone

        if (isRegistered && !shakeEnabled && !parallaxEnabled) {
            unregister()
        } else if (!isRegistered && (shakeEnabled || parallaxEnabled)) {
            register()
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_ACCELEROMETER) return

        val x = event.values[0]
        val y = event.values[1]
        val z = event.values[2]

        // Shake detection logic with 1.8s debounce so one back-and-forth shake never double-triggers
        if (shakeEnabled) {
            val acceleration = sqrt(x * x + y * y + z * z) - SensorManager.GRAVITY_EARTH
            if (acceleration > shakeThreshold) {
                val now = System.currentTimeMillis()
                if (now - lastShakeTime > 1800) {
                    lastShakeTime = now
                    WallpaperLog.d("MW_DEBUG", "Shake detected via WallpaperMotionSensor!")
                    onShake()
                }
            }
        }

        if (!parallaxEnabled) return

        val deltaX = x - currentRoll
        val deltaY = y - currentPitch

        if (abs(deltaX) > deadZoneThreshold || abs(deltaY) > deadZoneThreshold) {
            currentRoll += smoothingFactor * deltaX
            currentPitch += smoothingFactor * deltaY
            onParallaxUpdate(currentRoll, currentPitch)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
