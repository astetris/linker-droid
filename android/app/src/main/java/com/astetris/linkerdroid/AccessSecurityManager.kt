package com.astetris.linkerdroid

import android.content.Context
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import java.security.MessageDigest

object AccessSecurityManager {

    private const val PREF_NAME = "linkerdroid_security"
    private const val KEY_PASS_ENABLED = "access_pass_enabled"
    private const val KEY_SHARED_PASS_HASH = "shared_access_pass_hash"
    private const val KEY_SHARED_ADMIN_HASH = "shared_admin_pass_hash"
    private const val KEY_ADMIN_MODE_ENABLED = "admin_mode_enabled"

    const val DEFAULT_ACCESS_PASSWORD = "1246"
    const val DEFAULT_ADMIN_PASSWORD = "admin1246"

    @Volatile private var cachedSharedHash: String = ""
    @Volatile private var cachedAdminHash: String = ""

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

    fun isAdminModeEnabled(ctx: Context): Boolean =
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ADMIN_MODE_ENABLED, false)

    fun setAdminModeEnabled(ctx: Context, enabled: Boolean) {
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ADMIN_MODE_ENABLED, enabled)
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

    fun updateSharedAdminPassHash(ctx: Context, hash: String?) {
        val clean = hash?.trim() ?: ""
        cachedAdminHash = clean
        ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_SHARED_ADMIN_HASH, clean)
            .apply()
    }

    fun getEffectiveAdminPassHash(ctx: Context): String {
        if (cachedAdminHash.isNotEmpty()) return cachedAdminHash
        val saved = ctx.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SHARED_ADMIN_HASH, "") ?: ""
        if (saved.isNotEmpty()) {
            cachedAdminHash = saved
            return saved
        }
        return defaultAdminHash()
    }

    fun verifyAccessHash(ctx: Context, providedHash: String?): Boolean {
        if (!isAccessPassEnabled(ctx)) return true
        val expected = getEffectiveAccessPassHash(ctx)
        if (expected.isEmpty()) return true
        return !providedHash.isNullOrBlank() && providedHash == expected
    }

    fun logAccessForDevice(
        uid: String,
        targetDeviceId: String,
        viewerName: String,
        action: String,
        status: String = "start",
        authType: String = "",
        authSuccess: Boolean? = null
    ) {
        if (uid.isBlank() || targetDeviceId.isBlank()) return
        try {
            val data = mutableMapOf<String, Any>(
                "viewerName" to viewerName.ifBlank { "別端末" },
                "action" to action,
                "status" to status,
                "createdAt" to FieldValue.serverTimestamp()
            )
            if (authType.isNotEmpty()) data["authType"] = authType
            if (authSuccess != null) data["authSuccess"] = authSuccess
            FirebaseFirestore.getInstance()
                .collection("users").document(uid)
                .collection("devices").document(targetDeviceId)
                .collection("access_logs")
                .add(data)
        } catch (_: Throwable) {}
    }

    fun logAccess(
        ctx: Context,
        uid: String,
        viewerName: String,
        action: String,
        status: String = "start",
        authType: String = "",
        authSuccess: Boolean? = null
    ) {
        logAccessForDevice(uid, DeviceInfoHelper.getDeviceId(ctx), viewerName, action, status, authType, authSuccess)
    }
}
