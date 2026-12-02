package com.lossless.videocutter

import android.app.Application
import com.lossless.videocutter.util.CrashLogger

class LosslessCutterApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)
        CrashLogger.recordBreadcrumb("Application.onCreate")
    }
}
