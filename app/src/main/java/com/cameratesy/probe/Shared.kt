package com.cameratesy.probe

import android.net.Uri
import java.util.concurrent.CompletableFuture

/** Lens + settings chosen on the camera screen, handed to the editor for the photo just taken. */
object Shared {
    /** SAFE MODE (from the crash screen): no live lens effects, light meter or depth model this session. */
    @Volatile var safeMode = false
    @Volatile var lensId: String = "planar50"
    @Volatile var params: LensParams? = null

    /** The finished capture: [linear] = a RAW develop (absolute film LUTs); [note] is shown when it is swapped in. */
    /** [matchInv]: inverse of the colour-match matrix baked into a RAW develop (the editor's COLOR MATCH slider undoes it), row-major. */
    class Pending(val uri: Uri, val linear: Boolean, val note: String, val matchInv: FloatArray? = null, val phone: PhoneLook.Map? = null)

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
    class MeterShot(val grid: LightMeter.Grid, val evCapture: Float, @Volatile var evDev: Float, val orientation: Int, val crop: Float)
    @Volatile var meterShot: MeterShot? = null

    /**
     * RAW-based shots: the data that was developed (the merged burst / bracket, colour-matched), kept so the editor can
     * develop it again at another exposure (TAP metering: exposure before the tone mapping, the local tone map and
     * shoulder then keep the rest of the range - as a camera exposing for that spot would). [ev], [white]: the develop's
     * exposure and white point; [stats]: RawDevelop.stats of [inp]; [orientation] / [crop] as in [MeterShot].
     * ~100 MB for a merged 12 MP frame: dropped when the next picture is taken.
     */
    class DevShot(val inp: RawDevelop.Input, val ev: Float, val stats: FloatArray, val orientation: Int, val crop: Float)
    @Volatile var devShot: DevShot? = null
}
