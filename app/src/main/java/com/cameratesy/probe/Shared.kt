package com.cameratesy.probe

import android.net.Uri
import java.util.concurrent.CompletableFuture

/** Lens + settings chosen on the camera screen, handed to the editor for the photo just taken. */
object Shared {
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
     * METER mode: the shot's light map (absolute EV100 per cell of the RAW frame), so metering is chosen in the editor
     * after the shot. [evDev]: the exposure the develop was given (stops of gain on the RAW); [orientation] / [crop]:
     * how the picture sits in the sensor frame (rotation, centre crop for zoom).
     */
    class MeterShot(val grid: LightMeter.Grid, val evDev: Float, val orientation: Int, val crop: Float)
    @Volatile var meterShot: MeterShot? = null
}
