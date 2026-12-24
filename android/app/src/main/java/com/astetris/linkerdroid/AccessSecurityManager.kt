package com.astetris.linkerdroid

import android.content.Context
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import java.security.MessageDigest

object AccessSecurityManager {

    private const val PREF_NAME = "linkerdroid_security"
    private const val KEY_PASS_ENABLED = "access_pass_enabled"
    private const val KEY_SHARED_PASS_HASH = "shared_access_pass_hash"

    // 全端末共通の初期パスワード（管理者パネルからも全端末一括変更可能）
    const val DEFAULT_ACCESS_PASSWORD = "1246"
    const val DEFAULT_ADMIN_PASSWORD = "admin1246"

    @Volatile private var cachedSharedHash: String = ""

    fun sha256(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun hashAccessPassword(plain: String): String =
        if (plain.isEmpty()) "" else sha256("ld_access_v1:$plain")

    fun hashAdminPassword(plain: String): String =
        if (plain.isEmpty()) "" else sha256("ld_admin_v1:$plain")

    fun defaultAccessHash(): String = hashAccessPassword(DEFAULT_ACCESS_PASSWORD)
    fun defaultAdminHash(): String = hashAdminPassword(DEFAULT_ADMIN_PASSWORD)

    fun isAccessPassEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_PASS_ENABLED, false)

    fun setAccessPassEnabled(ctx: Context, enabled: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PASS_ENABLED, enabled)
            .apply()
    }

    fun updateSharedAccessPassHash(ctx: Context, hash: String?) {
        val clean = hash?.trim() ?: ""
        cachedSharedHash = clean
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_SHARED_PASS_HASH, clean)
            .apply()
    }

    fun getEffectiveAccessPassHash(ctx: Context): String {
        if (cachedSharedHash.isNotEmpty()) return cachedSharedHash
        val saved = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SHARED_PASS_HASH, "") ?: ""
        if (saved.isNotEmpty()) {
            cachedSharedHash = saved
            return saved
        }
        return defaultAccessHash()
    }

    fun verifyAccessHash(ctx: Context, providedHash: String?): Boolean {
        if (!isAccessPassEnabled(ctx)) return true
        val expected = getEffectiveAccessPassHash(ctx)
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
