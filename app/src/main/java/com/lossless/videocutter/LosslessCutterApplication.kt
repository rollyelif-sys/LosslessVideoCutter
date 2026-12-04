package com.lossless.videocutter

import android.app.Application
import com.lossless.videocutter.util.CrashLogger
import com.lossless.videocutter.util.SessionLogger

class LosslessCutterApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLogger.install(this)
        SessionLogger.init(this)
        CrashLogger.recordBreadcrumb("Application.onCreate")
    }
}
