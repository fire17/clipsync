package dev.fire17.clipsync

import android.app.Application
import computer.iroh.IrohAndroid
import dev.fire17.clipsync.link.Link

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // iroh-android's native-init helper (droidhand HandApp does the same before any Endpoint.bind).
        runCatching { IrohAndroid.installAndroidContext(this) }
            .onFailure { AppLog.log("app", "iroh android init failed: ${it.javaClass.simpleName}") }
        Link.init(this)
    }
}
