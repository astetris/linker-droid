package com.astetris.linkerdroid

import android.app.Notification
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore

class LinkerNotificationListener : NotificationListenerService() {

    private val auth by lazy { FirebaseAuth.getInstance() }
    private val db by lazy { FirebaseFirestore.getInstance() }
    private var lastHash = ""
    private var lastTime = 0L

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        if (sbn.packageName == packageName || sbn.isOngoing) return
        val user = auth.currentUser ?: return

        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: ""
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_TEXT))?.toString()?.trim() ?: ""
        if (title.isEmpty() && text.isEmpty()) return

        val sig = "${sbn.packageName}|$title|$text"
        val now = System.currentTimeMillis()
        if (sig == lastHash && now - lastTime < 3000) return
        lastHash = sig
        lastTime = now

        val appName = try {
            val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) { sbn.packageName }

        db.collection("users").document(user.uid).collection("notifications").add(
            mapOf(
                "packageName" to sbn.packageName,
                "appName" to appName,
                "title" to title.take(120),
                "text" to text.take(400),
                "deviceName" to Build.MODEL,
                "createdAt" to FieldValue.serverTimestamp()
            )
        )
    }
}
