package com.astetris.linkerdroid

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface

object DeviceInfoHelper {
    private const val PREF_DEV = "linkerdroid_device_profile"
    private const val KEY_NICKNAME = "device_nickname"

    fun getDeviceId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "android_device"

    fun getDeviceNickname(context: Context): String {
        val saved = context.applicationContext.getSharedPreferences(PREF_DEV, Context.MODE_PRIVATE)
            .getString(KEY_NICKNAME, "")?.trim() ?: ""
        return if (saved.isNotEmpty()) saved else Build.MODEL
    }

    fun setDeviceNickname(context: Context, nickname: String) {
        context.applicationContext.getSharedPreferences(PREF_DEV, Context.MODE_PRIVATE).edit()
            .putString(KEY_NICKNAME, nickname.trim())
            .apply()
    }

    fun getLocalIpAddress(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) return ip
                    }
                }
            }
        } catch (_: Exception) {}
        return ""
    }

    private fun hasPerm(ctx: Context, p: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    private fun isNotifListenerEnabled(ctx: Context): Boolean {
        val enabled = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
        return enabled.contains(ctx.packageName)
    }

    private fun hasStoragePerm(ctx: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            hasPerm(ctx, Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }

    @Suppress("DEPRECATION")
    fun collectStatus(context: Context, port: Int, token: String): Map<String, Any> {
        val batIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100 / scale) else 0
        val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val batteryTemp = (batIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0

        val stat = StatFs(Environment.getDataDirectory().path)
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

        var ssid = "Wi-Fi"
        try {
            val raw = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo?.ssid?.replace("\"", "")
            if (!raw.isNullOrBlank() && raw != "<unknown ssid>") ssid = raw
        } catch (_: Exception) {}

        val verName = try { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.7.13" } catch (_: Exception) { "1.7.13" }
        val postNotifOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || hasPerm(context, Manifest.permission.POST_NOTIFICATIONS)
        val dndOk = try { (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).isNotificationPolicyAccessGranted } catch (_: Exception) { false }

        val passEnabled = AccessSecurityManager.isAccessPassEnabled(context)
        val passHash = if (passEnabled) AccessSecurityManager.getEffectiveAccessPassHash(context) else ""
        val nick = getDeviceNickname(context)
        val displayName = if (nick != Build.MODEL) "$nick (${Build.MODEL})" else "${Build.MANUFACTURER} ${Build.MODEL}"

        return hashMapOf(
            "name" to displayName,
            "nickname" to nick,
            "model" to Build.MODEL,
            "androidVersion" to Build.VERSION.RELEASE,
            "appVersion" to verName,
            "battery" to batteryPct,
            "isCharging" to isCharging,
            "batteryTemp" to batteryTemp,
            "storageTotalMb" to (stat.totalBytes / (1024 * 1024)),
            "storageFreeMb" to (stat.availableBytes / (1024 * 1024)),
            "ramTotalMb" to (mi.totalMem / (1024 * 1024)),
            "ramUsedMb" to ((mi.totalMem - mi.availMem) / (1024 * 1024)),
            "wifiSsid" to ssid,
            "localIp" to getLocalIpAddress(),
            "serverPort" to port,
            "serverToken" to token,
            "volMedia" to audio.getStreamVolume(AudioManager.STREAM_MUSIC),
            "volMediaMax" to audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC),
            "volRing" to audio.getStreamVolume(AudioManager.STREAM_RING),
            "volRingMax" to audio.getStreamMaxVolume(AudioManager.STREAM_RING),
            "screenSharing" to WebRtcScreenHost.isCapturing,
            "privacyMode" to WebRtcScreenHost.privacyMode,
            "remoteControlReady" to (LinkerAccessibilityService.instance != null),
            "currentAppPkg" to LinkerAccessibilityService.currentAppPkg,
            "currentAppName" to LinkerAccessibilityService.currentAppName,
            "currentBrowserUrl" to LinkerAccessibilityService.currentBrowserUrl,
            "permCamera" to hasPerm(context, Manifest.permission.CAMERA),
            "permMic" to hasPerm(context, Manifest.permission.RECORD_AUDIO),
            "permNotifListener" to isNotifListenerEnabled(context),
            "permPostNotif" to postNotifOk,
            "permStorage" to hasStoragePerm(context),
            "permDndPolicy" to dndOk,
            "lastVolumeError" to RemoteVolumeHelper.lastError,
            "hostBgmEnabled" to WebRtcScreenHost.hostBgmEnabled,
            "hostAllowRemote" to WebRtcScreenHost.hostAllowRemoteControl,
            "accessPassEnabled" to passEnabled,
            "accessPassHash" to passHash,
            "isBeingViewed" to WebRtcScreenHost.isSessionActive,
            "activeViewerCount" to WebRtcScreenHost.activeViewerCount,
            "activeViewerName" to WebRtcScreenHost.activeViewerName,
            "activeSessionMode" to WebRtcScreenHost.activeSessionMode,
            "activeViewers" to WebRtcScreenHost.getActiveViewersForFirestore(),
            "online" to true
        )
    }
}
