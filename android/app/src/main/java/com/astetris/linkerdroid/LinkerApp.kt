package com.astetris.linkerdroid

import android.app.Application
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LinkerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        WebRtcScreenHost.loadPrefs(this)
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                val trace = Log.getStackTraceString(throwable).take(3500)
                val msg = "[$ts / ${thread.name}]\n$trace"
                getSharedPreferences("linkerdroid_crash", MODE_PRIVATE)
                    .edit()
                    .putString("last_crash", msg)
                    .commit()
            } catch (_: Throwable) {}
            prev?.uncaughtException(thread, throwable)
        }
    }
}
