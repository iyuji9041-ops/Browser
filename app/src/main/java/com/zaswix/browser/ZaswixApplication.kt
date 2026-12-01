package com.zaswix.browser

import android.app.Application
import com.zaswix.browser.util.CrashLogManager
import java.lang.ref.WeakReference

object MemoryTrimDispatcher {
    @Volatile
    private var listener: WeakReference<(Int) -> Unit>? = null

    fun register(onTrim: (Int) -> Unit) {
        listener = WeakReference(onTrim)
    }

    fun dispatch(level: Int) {
        listener?.get()?.invoke(level)
    }
}

class ZaswixApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Install crash logging before any UI/engine code runs so early startup crashes are captured.
        CrashLogManager.install(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        MemoryTrimDispatcher.dispatch(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        @Suppress("DEPRECATION")
        MemoryTrimDispatcher.dispatch(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }
}
