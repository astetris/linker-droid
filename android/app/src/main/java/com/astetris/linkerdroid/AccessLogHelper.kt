package com.astetris.linkerdroid

import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore

object AccessLogHelper {
    fun record(
        uid: String,
        deviceId: String,
        viewerName: String,
        action: String,
        status: String = "ok",
        detail: String = ""
    ) {
        if (uid.isBlank() || deviceId.isBlank()) return
        try {
            FirebaseFirestore.getInstance()
                .collection("users").document(uid)
                .collection("devices").document(deviceId)
                .collection("access_logs")
                .add(
                    mapOf(
                        "viewerName" to viewerName.ifBlank { "別端末" },
                        "action" to action,
                        "status" to status,
                        "detail" to detail,
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                )
        } catch (_: Throwable) {}
    }
}
