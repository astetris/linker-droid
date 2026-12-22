package com.astetris.linkerdroid

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import java.net.Inet4Address
import java.net.NetworkInterface

object DeviceInfoHelper {

    fun getDeviceId(context: Context): String {
        return Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            ?: "android_device"
    }

    fun getLocalIpAddress(): String {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            return ip
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return ""
    }

    @Suppress("DEPRECATION")
    fun collectStatus(context: Context, port: Int, token: String): Map<String, Any> {
        val batIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val batteryPct = if (level >= 0 && scale > 0) (level * 100 / scale) else 0
        val status = batIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val tempTenths = batIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val batteryTemp = tempTenths / 10.0

        val stat = StatFs(Environment.getDataDirectory().path)
        val storageTotalMb = stat.totalBytes / (1024 * 1024)
        val storageFreeMb = stat.availableBytes / (1024 * 1024)

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val ramTotalMb = mi.totalMem / (1024 * 1024)
        val ramUsedMb = (mi.totalMem - mi.availMem) / (1024 * 1024)

        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val volMedia = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val volMediaMax = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val volRing = audio.getStreamVolume(AudioManager.STREAM_RING)
        val volRingMax = audio.getStreamMaxVolume(AudioManager.STREAM_RING)

        var ssid = "Wi-Fi"
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val raw = wm.connectionInfo?.ssid?.replace("\"", "")
            if (!raw.isNullOrBlank() && raw != "<unknown ssid>") ssid = raw
        } catch (_: Exception) {}

        val verName = try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        } catch (_: Exception) { "1.0.0" }

        return hashMapOf(
            "name" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "model" to Build.MODEL,
            "androidVersion" to Build.VERSION.RELEASE,
            "appVersion" to verName,
            "battery" to batteryPct,
            "isCharging" to isCharging,
            "batteryTemp" to batteryTemp,
            "storageTotalMb" to storageTotalMb,
            "storageFreeMb" to storageFreeMb,
            "ramTotalMb" to ramTotalMb,
            "ramUsedMb" to ramUsedMb,
            "wifiSsid" to ssid,
            "localIp" to getLocalIpAddress(),
            "serverPort" to port,
            "serverToken" to token,
            "volMedia" to volMedia,
            "volMediaMax" to volMediaMax,
            "volRing" to volRing,
            "volRingMax" to volRingMax,
            "online" to true
        )
    }
}
