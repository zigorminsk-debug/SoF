package dev.sof.messenger

import android.app.Application
import dev.sof.messenger.app.SofRuntime

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        SofRuntime.attach(this)
    }
}
