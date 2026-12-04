package com.cameratesy.probe

import kotlin.math.abs

/**
 * The decisions of a camera hand-over (LiveRenderer), kept free of GL so they can be tested:
 *  - how long to keep the old camera running (pre-roll) so the frames banked by playing slower cover the gap,
 *  - which banked old-camera frame to show at a given time,
 *  - when a new-camera frame is good enough to show (its first frames after opening are black or far off).
 */
class Handover(val rate: Double = 0.4) {
    /** Pre-roll (ns) for an expected gap [gapEstNs] when frames are already shown [delayNs] late. */
    fun prerollNs(gapEstNs: Double, delayNs: Double): Double =
        ((rate * gapEstNs - delayNs) / (1 - rate)).coerceIn(0.0, 450e6)

    /** Play-out clock: advances at [rate] of real time. */
    fun advance(playT: Long, dtNs: Long): Long = playT + (dtNs * rate).toLong()

    /** Index of the newest old-camera frame at or before [playT] (frames [times] with time <= [lastOld]), or -1. */
    fun pick(times: LongArray, valid: BooleanArray, playT: Long, lastOld: Long): Int {
        var best = -1; var bestT = Long.MIN_VALUE
        val t = minOf(playT, lastOld)
        for (i in times.indices) if (valid[i] && times[i] <= lastOld && times[i] <= t && times[i] > bestT) { best = i; bestT = times[i] }
        if (best < 0) for (i in times.indices) if (valid[i] && times[i] <= lastOld && (best < 0 || times[i] < bestT)) { best = i; bestT = times[i] }
        return best
    }

    private var oldLuma = 0f; private var n = 0; private var prev = -1f
    fun startGap(lastOldLuma: Float) { oldLuma = lastOldLuma; n = 0; prev = -1f }
    val newFrames get() = n

    /** A new-camera frame of mean brightness [luma], [sinceGapNs] after the old camera closed: accept it? */
    fun accept(luma: Float, sinceGapNs: Long): String? {
        n++
        val stable = prev >= 0f && abs(luma - prev) < 0.10f * maxOf(luma, 0.02f)
        prev = luma
        val close = oldLuma < 0.03f || (luma > 0.45f * oldLuma && luma < 2.2f * oldLuma)
        return when {
            n >= 3 && close && stable -> "new frame"
            sinceGapNs > 1_800_000_000L && luma > 0.01f -> "accepted on timeout"
            else -> null
        }
    }
}
