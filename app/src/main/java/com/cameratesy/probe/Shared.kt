package com.cameratesy.probe

import android.graphics.Bitmap
import java.util.concurrent.CompletableFuture

/** Lens + settings chosen on the camera screen, handed to the editor for the photo just taken. */
object Shared {
    /** SAFE MODE (from the crash screen): no live lens effects, light meter or depth model this session. */
    @Volatile var safeMode = false
    @Volatile var lensId: String = "planar50"
    @Volatile var params: LensParams? = null

    /**
     * The finished capture: the full-size picture in memory. [linear] = a RAW develop
     * (absolute film LUTs), [whiteT] its shoulder white (RawDevelop.Output.whiteT); [note] is shown when it is swapped in.
     * [matchInv]: inverse of the colour-match matrix baked into a RAW develop (the editor's COLOR MATCH slider undoes it), row-major.
     */
    class Pending(val bitmap: Bitmap, val whiteT: Float, val linear: Boolean, val note: String, val matchInv: FloatArray? = null, val phone: PhoneLook.Map? = null)

    /**
     * A capture still being processed (HDR+ merge, RAW develop). The editor opens at once on a quick image (the burst's
     * first frame / the phone JPEG) and swaps this in when it completes; null = keep the quick image.
     */
    @Volatile var pending: CompletableFuture<Pending?>? = null

    /**
     * RAW-based shots (RAW, HDR, METER): the shot's light map (absolute EV100 per cell of the RAW frame), so metering can
     * be chosen in the editor after the shot. [evCapture]: the exposure of the data that was developed (an HDR merge is
     * scaled to its reference frame, not to the frame the map was read from); [evDev]: the exposure the develop was given
     * (stops of gain on that data); [orientation] / [crop]: how the picture sits in the sensor frame.
     */
    class MeterShot(val grid: LightMeter.Grid, val evCapture: Float, val evDev: Float, val orientation: Int, val crop: Float)
    @Volatile var meterShot: MeterShot? = null

    /**
     * RAW-based shots: the data that was developed (the merged burst / bracket, colour-matched), kept so the editor can
     * develop it again at another exposure - as if the shot had been taken at that exposure (EXPOSURE, metering, TAP).
     * [ev]: the exposure it was developed at; [stats]: RawDevelop.stats of [inp]; [orientation] / [crop] as in
     * [MeterShot]. [gpu]: the shot on the GPU with everything done that no exposure changes. ~25 MB, and ~100 MB there:
     * dropped with its editor, or when the next picture is taken.
     */
    class DevShot(val inp: RawDevelop.Input, val ev: Float, val stats: FloatArray, val orientation: Int, val crop: Float) {
        @Volatile var gpu: GpuDevelop? = null           // set and used on the GPU thread once the editor has it
        @Volatile var dropped = false; private set
        fun drop() { dropped = true; Gpu.post { gpu?.close(); gpu = null } }
    }
    @Volatile var devShot: DevShot? = null

    /** What is kept of the last shot for the editor's exposure controls, given up. */
    fun dropShot() { meterShot = null; devShot?.drop(); devShot = null }
}
