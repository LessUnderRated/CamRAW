package com.cameratesy.probe

import android.app.Application

/** Starts loading/compiling Depth Pro 2 for the NPU the instant the app process launches. */
class LensApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        CrashLog.checkLastExit(this)          // native crashes / ANRs of the last run, which no Java handler sees
        DepthEngine.warmUp(this)
    }
}
