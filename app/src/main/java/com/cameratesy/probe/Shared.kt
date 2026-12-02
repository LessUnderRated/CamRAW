package com.cameratesy.probe

/** Lens + settings chosen on the camera screen, handed to the editor for the photo just taken. */
object Shared {
    @Volatile var lensId: String = "planar50"
    @Volatile var params: LensParams? = null
}
