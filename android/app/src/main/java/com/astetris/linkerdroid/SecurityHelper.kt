package com.astetris.linkerdroid

import android.content.Context
import java.security.MessageDigest

object SecurityHelper {
    private const val PREF = "linkerdroid_security"
    const val DEFAULT_ADMIN_PASS = "aste2026"

    fun sha256(raw: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        val bytes = md.digest(raw.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun defaultAdminHash(): String = sha256(DEFAULT_ADMIN_PASS)

    fun isAccessPassEnabled(ctx: Context): Boolean {
        val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val enabled = sp.getBoolean("access_pass_enabled", false)
        val hash = sp.getString("access_pass_hash", "") ?: ""
        return enabled && hash.isNotEmpty()
    }

    fun getAccessPassPlain(ctx: Context): String {
        val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return sp.getString("access_pass_plain", "") ?: ""
    }

    fun getAccessPassHash(ctx: Context): String {
        val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return if (isAccessPassEnabled(ctx)) (sp.getString("access_pass_hash", "") ?: "") else ""
    }

    fun saveAccessPassword(ctx: Context, enabled: Boolean, plain: String) {
        val sp = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val trimmed = plain.trim()
        val hash = if (trimmed.isNotEmpty()) sha256(trimmed) else ""
        sp.edit()
            .putBoolean("access_pass_enabled", enabled && hash.isNotEmpty())
            .putString("access_pass_plain", trimmed)
            .putString("access_pass_hash", hash)
            .apply()
    }

    fun verifyAccessPassHash(ctx: Context, incomingHash: String?): Boolean {
        if (!isAccessPassEnabled(ctx)) return true
        val expected = getAccessPassHash(ctx)
        return expected.isNotEmpty() && incomingHash == expected
    }
}
