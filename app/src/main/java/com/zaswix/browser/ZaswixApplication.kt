package com.zaswix.browser

import android.app.Application
import com.zaswix.browser.util.CrashLogManager

class ZaswixApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Install crash logging before any UI/engine code runs so early startup crashes are captured.
        CrashLogManager.install(this)
    }
}
