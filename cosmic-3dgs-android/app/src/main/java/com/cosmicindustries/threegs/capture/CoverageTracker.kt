package com.cosmicindustries.threegs.capture

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.File
import kotlin.math.asin
import kotlin.math.atan2

/**
 * What a photo is for. The first four are walk-around orbits that fill the heading ring;
 * the rest are counted photos: close-ups, the cabin and the tape-measure scale shots.
 */
enum class Pass(val label: String, val orbit: Boolean) {
    LOW("Low", true), MID("Mid", true), HIGH("High", true), UNDER("Under", true),
    DETAIL("Detail", false), CABIN("Cabin", false), SCALE("Scale", false);

    companion object {
        val orbits: List<Pass> get() = entries.filter { it.orbit }
    }
}

/** Where the back camera is pointing: elevation (+ up, - down) and heading, in degrees. */
data class CameraPose(val elevationDeg: Float, val headingDeg: Float)

/**
 * Coverage tracker. You pick the pass you're on (low / mid / high / underside);
 * each saved frame fills the 10-degree heading sector the camera was pointing at.
 * Build 005: 36 sectors instead of 12, and consecutive photos more than [MAX_STEP_DEG]
 * apart leave a gap (red on the ring) that has to be filled before the pass counts as done,
 * because the van scan split into pieces exactly where photos were 20 to 40 degrees apart.
 *
 * Uses the game rotation vector (gyro + accelerometer, no compass) so the metal
 * of the aircraft or a hangar can't throw the heading off. It drifts a few degrees
 * over minutes, which is fine for "did I go all the way around". It is guidance only;
 * COLMAP still computes the real camera poses.
 */
class CoverageTracker(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? =
        sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val rotation = FloatArray(9)

    /** Latest camera pose. Compose state, updated on the main thread by the sensor callback. */
    var latestPose: CameraPose? by mutableStateOf<CameraPose?>(null)
        private set

    /** Filled sectors per pass. Compose state, so the UI redraws as frames land. */
    val filled = mutableStateMapOf<Pass, Set<Int>>().apply { Pass.entries.forEach { put(it, emptySet()) } }

    /** Kept photos per pass (all passes, orbit or not). */
    val photos = mutableStateMapOf<Pass, Int>().apply { Pass.entries.forEach { put(it, 0) } }

    /** Sectors skipped between two consecutive photos of a pass and not filled since. */
    val gaps = mutableStateMapOf<Pass, Set<Int>>().apply { Pass.entries.forEach { put(it, emptySet()) } }

    /** Heading of the last kept photo of each orbit pass, for the turn-since-last-photo warning. */
    val lastHeading = mutableStateMapOf<Pass, Float>()

    /** Kept photos per walk-through step id (cabin and eyepoint share a pass). */
    val stepPhotos = mutableStateMapOf<String, Int>()

    val hasSensor: Boolean get() = sensor != null

    fun start() {
        sensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop() = sensorManager.unregisterListener(this)

    override fun onSensorChanged(event: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(rotation, event.values)
        // The back camera looks along the device's -Z axis. In world coords (x east, y north, z up):
        val lx = -rotation[2]
        val ly = -rotation[5]
        val lz = -rotation[8]
        val elevation = Math.toDegrees(asin(lz.coerceIn(-1f, 1f).toDouble())).toFloat()
        val heading = ((Math.toDegrees(atan2(lx.toDouble(), ly.toDouble())) + 360.0) % 360.0).toFloat()
        latestPose = CameraPose(elevation, heading)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * Call after a frame is kept. Returns how far the camera turned since the last kept photo of
     * this pass (signed degrees), or null for the first photo or without a sensor reading.
     */
    fun recordFrame(pass: Pass, pose: CameraPose?, step: String? = null): Float? {
        photos[pass] = (photos[pass] ?: 0) + 1
        if (step != null) stepPhotos[step] = (stepPhotos[step] ?: 0) + 1
        if (!pass.orbit) return null
        pose ?: return null
        return fillHeading(pass, pose.headingDeg)
    }

    private fun fillHeading(pass: Pass, heading: Float): Float? {
        val sector = sectorOf(heading)
        val prev = lastHeading[pass]
        val turn = prev?.let { turnBetween(it, heading) }
        if (prev != null && turn != null && kotlin.math.abs(turn) > MAX_STEP_DEG) {
            // Mark every sector strictly between the two photos as a gap.
            val skipped = mutableSetOf<Int>()
            val steps = (kotlin.math.abs(turn) / (360f / SECTORS)).toInt()
            for (k in 1..steps) {
                val h = prev + kotlin.math.sign(turn) * k * (360f / SECTORS)
                val s = sectorOf(((h % 360f) + 360f) % 360f)
                if (s != sector && s != sectorOf(prev)) skipped += s
            }
            gaps[pass] = (gaps[pass] ?: emptySet()) + skipped
        }
        filled[pass] = (filled[pass] ?: emptySet()) + sector
        gaps[pass] = (gaps[pass] ?: emptySet()) - (filled[pass] ?: emptySet())
        lastHeading[pass] = heading
        return turn
    }

    /** Degrees the camera has turned since the last kept photo of [pass], or null. */
    fun turnSinceLast(pass: Pass): Float? {
        val prev = lastHeading[pass] ?: return null
        val now = latestPose?.headingDeg ?: return null
        return turnBetween(prev, now)
    }

    /** Forget where the last photo was (after a pause, so walking back doesn't read as a gap). */
    fun breakChain(pass: Pass) {
        lastHeading.remove(pass)
    }

    fun count(pass: Pass): Int = filled[pass]?.size ?: 0

    fun gapCount(pass: Pass): Int = gaps[pass]?.size ?: 0

    fun photoCount(pass: Pass): Int = photos[pass] ?: 0

    /** Rebuilds coverage from an existing capture-manifest.json (reopening a project). */
    fun restoreFrom(manifest: File) {
        Pass.entries.forEach { filled[it] = emptySet(); photos[it] = 0; gaps[it] = emptySet() }
        stepPhotos.clear()
        lastHeading.clear()
        if (!manifest.isFile) return
        val frames = runCatching { JSONObject(manifest.readText()).optJSONArray("frames") }.getOrNull() ?: return
        for (i in 0 until frames.length()) {
            val f = frames.optJSONObject(i) ?: continue
            if (f.optBoolean("rejected", false)) continue
            val pass = runCatching { Pass.valueOf(f.optString("pass")) }.getOrNull() ?: continue
            photos[pass] = (photos[pass] ?: 0) + 1
            f.optString("step", "").takeIf { it.isNotEmpty() && it != "null" }?.let { stepPhotos[it] = (stepPhotos[it] ?: 0) + 1 }
            if (!pass.orbit || !f.has("headingDeg")) continue
            fillHeading(pass, f.getDouble("headingDeg").toFloat())
        }
    }

    companion object {
        const val SECTORS = 36
        /** Largest turn between two photos that the aligner reliably bridges (van scan: 13 deg joined, 17+ often didn't). */
        const val MAX_STEP_DEG = 12f
        /** Warn while walking once the camera has turned this far without a new photo. */
        const val WARN_TURN_DEG = 8f
        fun sectorOf(headingDeg: Float): Int = ((headingDeg % 360f) / (360f / SECTORS)).toInt().coerceIn(0, SECTORS - 1)
        /** Signed shortest turn from a to b, -180..180. */
        fun turnBetween(a: Float, b: Float): Float = ((b - a + 540f) % 360f) - 180f
    }
}
