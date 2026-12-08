package com.cameratesy.probe

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.sqrt

/**
 * Gyroscope history for the HDR burst ("motion metering", as Night Sight does it - Liba et al. 2019): how fast the
 * phone turns right now, how much it turned between two frames and during one frame's exposure.
 * Rates are rad/s in the Android sensor frame (portrait natural orientation: x right, y up, z out of the screen);
 * timestamps are elapsedRealtimeNanos, the clock of the camera's SENSOR_TIMESTAMP when its source is REALTIME.
 */
class Gyro(ctx: Context) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val sensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    val available get() = sensor != null
    private val n = 2048
    private val t = LongArray(n); private val wx = FloatArray(n); private val wy = FloatArray(n); private val wz = FloatArray(n)
    private var head = 0; private var count = 0
    private val lock = Any()

    /** As fast as the gyro goes (HIGH_SAMPLING_RATE_SENSORS is declared in the manifest: without it Android caps the rate at
     *  200 Hz, and Android 17 throws a SecurityException for "fastest", which crashed the app on every start). If the
     *  system still refuses, 200 Hz (5 ms) needs no permission; failing that, no gyro - motion metering does without. */
    fun start() {
        val s = sensor ?: return
        try { sm.registerListener(this, s, SensorManager.SENSOR_DELAY_FASTEST) }
        catch (_: SecurityException) { try { sm.registerListener(this, s, 5_000) } catch (_: Throwable) {} }
        catch (_: Throwable) {}
    }
    fun stop() { sm.unregisterListener(this) }

    override fun onSensorChanged(e: SensorEvent) {
        synchronized(lock) { t[head] = e.timestamp; wx[head] = e.values[0]; wy[head] = e.values[1]; wz[head] = e.values[2]; head = (head + 1) % n; if (count < n) count++ }
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    private inline fun each(from: Long, to: Long, f: (Long, Float, Float, Float) -> Unit) {
        synchronized(lock) {
            for (k in 0 until count) { val i = (head - count + k + n) % n; if (t[i] in from..to) f(t[i], wx[i], wy[i], wz[i]) }
        }
    }

    private fun latest(): Long = synchronized(lock) { if (count == 0) 0L else t[(head - 1 + n) % n] }

    /** Mean rate (x, y, z) and RMS speed over the last [windowNs]; null without samples. */
    fun recent(windowNs: Long = 120_000_000L): FloatArray? {
        val end = latest(); if (end == 0L) return null
        var sx = 0f; var sy = 0f; var sz = 0f; var s2 = 0f; var k = 0
        each(end - windowNs, end) { _, x, y, z -> sx += x; sy += y; sz += z; s2 += x * x + y * y + z * z; k++ }
        if (k == 0) return null
        return floatArrayOf(sx / k, sy / k, sz / k, sqrt(s2 / k))
    }

    /** Rotation (rad about x, y, z) from [t0] to [t1] (signed: t1 < t0 gives the reverse); null if not covered. */
    fun rotation(t0: Long, t1: Long): FloatArray? {
        val a = minOf(t0, t1); val b = maxOf(t0, t1)
        var ax = 0.0; var ay = 0.0; var az = 0.0
        var prev = -1L; var px = 0f; var py = 0f; var pz = 0f; var first = -1L
        each(a - 20_000_000L, b + 20_000_000L) { ts, x, y, z ->
            if (first < 0) first = ts
            if (prev >= 0) {
                val lo = maxOf(prev, a); val hi = minOf(ts, b)
                if (hi > lo) { val dt = (hi - lo) * 1e-9; ax += 0.5 * (x + px) * dt; ay += 0.5 * (y + py) * dt; az += 0.5 * (z + pz) * dt }
            }
            prev = ts; px = x; py = y; pz = z
        }
        if (first < 0 || first > a + 30_000_000L || prev < b - 30_000_000L) return null
        val s = if (t1 >= t0) 1.0 else -1.0
        return floatArrayOf((ax * s).toFloat(), (ay * s).toFloat(), (az * s).toFloat())
    }

    /** RMS angular speed during [t0, t0 + durNs] (rad/s); null if not covered. */
    fun speedDuring(t0: Long, durNs: Long): Float? {
        var s2 = 0f; var k = 0
        each(t0 - 3_000_000L, t0 + durNs + 3_000_000L) { _, x, y, z -> s2 += x * x + y * y + z * z; k++ }
        return if (k == 0) null else sqrt(s2 / k)
    }

    companion object {
        /**
         * Image motion (raw sensor pixels) of scene content at raw position (x, y) for a small device rotation [rot]
         * (rad, sensor frame), back camera: in the upright picture (u right, v down) du = f*ry - rz*v,
         * dv = f*rx + rz*u (u, v from the centre); then into the sensor's own axes by [orient] (SENSOR_ORIENTATION).
         */
        fun imageShift(rot: FloatArray, x: Float, y: Float, w: Int, h: Int, fPx: Float, orient: Int): FloatArray {
            val cx = x - w / 2f; val cy = y - h / 2f
            // raw offset -> upright offset
            val (u, v) = when (orient) { 90 -> -cy to cx; 180 -> -cx to -cy; 270 -> cy to -cx; else -> cx to cy }
            val du = fPx * rot[1] - rot[2] * v; val dv = fPx * rot[0] + rot[2] * u
            // upright shift -> raw shift (inverse of the above)
            return when (orient) { 90 -> floatArrayOf(dv, -du); 180 -> floatArrayOf(-du, -dv); 270 -> floatArrayOf(-dv, du); else -> floatArrayOf(du, dv) }
        }
    }
}
