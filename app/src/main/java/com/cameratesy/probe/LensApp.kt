package com.cameratesy.probe

import android.app.Application

/** Starts loading/compiling Depth Pro 2 for the NPU the instant the app process launches. */
class LensApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // the crash screen's own process loads nothing: it has to open even when the rest is what crashes
        if (getProcessName().endsWith(":crash")) return
        CrashLog.install(this)
        CrashLog.checkLastExit(this)          // native crashes / ANRs / kills of the last run, which no Java handler sees
        if (!CrashLog.has(this)) DepthEngine.warmUp(this)   // after a crash: nothing heavy until the log has been seen
    }
}
