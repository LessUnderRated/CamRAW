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
        ((rate * gapEstNs - delayNs) / (1 - rate)).coerceIn(0.0, 650e6)

    /**
     * Expected gap per kind of switch (0 = another camera: close + open + warm-up, logged 525-755 ms on the S26;
     * 1 = a new session on the same camera, 40-170 ms). Sized from the longest of the recent gaps, not their mean:
     * running out of banked frames costs a visible hold, a slightly long pre-roll only a little slow motion.
     */
    private val recent = arrayOf(ArrayDeque(listOf(650e6)), ArrayDeque(listOf(200e6)))
    fun gapEstimate(kind: Int): Double = (recent[kind].maxOrNull() ?: 650e6) * 1.1
    fun record(kind: Int, gapNs: Double) {
        val q = recent[kind]; q.addLast(gapNs.coerceAtMost(1_000e6)); while (q.size > 4) q.removeFirst()
    }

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
        // staged: close to the old brightness and steady; later, steady and clearly not black; at last anything lit
        // (logged: two switches never landed inside the close band and held 1.8 s)
        return when {
            n >= 3 && close && stable -> "new frame"
            n >= 3 && sinceGapNs > 700_000_000L && stable && luma > 0.25f * oldLuma -> "steady frame"
            sinceGapNs > 1_200_000_000L && luma > 0.01f -> "accepted on timeout"
            else -> null
        }
    }
}
