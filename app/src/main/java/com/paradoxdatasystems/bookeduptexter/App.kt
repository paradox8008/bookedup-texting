package com.paradoxdatasystems.bookeduptexter

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class App : Application() {
    companion object {
        /** For short jobs that must outlive a screen (e.g. telling the server we disconnected). */
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
    }
}
