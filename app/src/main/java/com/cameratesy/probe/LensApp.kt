package com.cameratesy.probe

import android.app.Application

/** Starts loading/compiling Depth Pro 2 for the NPU the instant the app process launches. */
class LensApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        DepthEngine.warmUp(this)
    }
}
