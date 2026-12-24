package com.astetris.linkerdroid

import android.content.Context
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import java.security.MessageDigest

object AccessSecurityManager {

    private const val PREF_NAME = "linkerdroid_security"
    private const val KEY_PASS_ENABLED = "access_pass_enabled"
    private const val KEY_PASS_PLAIN = "access_pass_plain"
    private const val KEY_PASS_HASH = "access_pass_hash"

    // 初期管理者パスワード（管理パネル内から変更可能）
    const val DEFAULT_ADMIN_PASSWORD = "admin1246"

    fun sha256(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun hashAccessPassword(plain: String): String =
        if (plain.isEmpty()) "" else sha256("ld_access_v1:$plain")

    fun hashAdminPassword(plain: String): String =
        if (plain.isEmpty()) "" else sha256("ld_admin_v1:$plain")

    fun defaultAdminHash(): String = hashAdminPassword(DEFAULT_ADMIN_PASSWORD)

    fun isAccessPassEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PASS_ENABLED, false)

    fun getAccessPassPlain(ctx: Context): String =
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PASS_PLAIN, "") ?: ""

    fun getAccessPassHash(ctx: Context): String {
        val sp = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val saved = sp.getString(KEY_PASS_HASH, "") ?: ""
        if (saved.isNotEmpty()) return saved
        val plain = sp.getString(KEY_PASS_PLAIN, "") ?: ""
        return if (plain.isNotEmpty()) hashAccessPassword(plain) else ""
    }

    fun saveAccessPass(ctx: Context, enabled: Boolean, plain: String) {
        val trimmed = plain.trim()
        val effectiveEnabled = enabled && trimmed.isNotEmpty()
        val hash = if (trimmed.isNotEmpty()) hashAccessPassword(trimmed) else ""
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PASS_ENABLED, effectiveEnabled)
            .putString(KEY_PASS_PLAIN, trimmed)
            .putString(KEY_PASS_HASH, hash)
            .apply()
    }

    fun verifyAccessHash(ctx: Context, providedHash: String?): Boolean {
        if (!isAccessPassEnabled(ctx)) return true
        val expected = getAccessPassHash(ctx)
        if (expected.isEmpty()) return true
        return !providedHash.isNullOrBlank() && providedHash == expected
    }

    fun logAccess(
        ctx: Context,
        uid: String,
        viewerName: String,
        action: String,
        status: String = "start"
    ) {
        if (uid.isBlank()) return
        try {
            val deviceId = DeviceInfoHelper.getDeviceId(ctx)
            FirebaseFirestore.getInstance()
                .collection("users").document(uid)
                .collection("devices").document(deviceId)
                .collection("access_logs")
                .add(
                    mapOf(
                        "viewerName" to viewerName.ifBlank { "別端末" },
                        "action" to action,
                        "status" to status,
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                )
        } catch (_: Throwable) {}
    }
}
