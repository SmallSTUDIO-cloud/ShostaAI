package ai.shosta.app.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File

object NetworkProbe {
    /** Best-effort Wi-Fi detection for the "Wi-Fi recommended" hint. */
    fun isWifi(context: Context): Boolean = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val network = cm?.activeNetwork
        val caps = network?.let { cm.getNetworkCapabilities(it) }
        caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    } catch (_: Exception) {
        false
    }
}

object BatteryProbe {
    /**
     * Best-effort battery snapshot via the sticky ACTION_BATTERY_CHANGED
     * intent (no receiver registration needed). Null when unavailable.
     */
    fun snapshot(context: Context): String? = try {
        val intent = context.registerReceiver(
            null,
            android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED),
        ) ?: return null
        val level = intent.getIntExtra(android.content.BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(android.content.BatteryManager.EXTRA_SCALE, 100)
        val tempDeciC = intent.getIntExtra(android.content.BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        val voltageMv = intent.getIntExtra(android.content.BatteryManager.EXTRA_VOLTAGE, -1)
        val status = intent.getIntExtra(android.content.BatteryManager.EXTRA_STATUS, -1)
        val charging = status == android.content.BatteryManager.BATTERY_STATUS_CHARGING ||
            status == android.content.BatteryManager.BATTERY_STATUS_FULL
        val pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        buildString {
            if (pct >= 0) append("$pct%")
            append(if (charging) " (charging)" else " (on battery)")
            if (tempDeciC != Int.MIN_VALUE) append(" · ${tempDeciC / 10.0} °C")
            if (voltageMv > 0) append(" · ${voltageMv} mV")
        }
    } catch (_: Exception) {
        null
    }

    /** Instantaneous current now (µA), negative when discharging. Null when unavailable. */
    fun currentNowMicros(context: Context): Long? = try {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
        bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)?.toLong()
    } catch (_: Exception) {
        null
    }
}

object CpuProbe {
    /** Cumulative CPU busy% since boot (from /proc/stat) - instant, nonblocking. */
    fun busySinceBoot(): String? = try {
        val line = File("/proc/stat").readLines().firstOrNull { it.startsWith("cpu ") } ?: return null
        val parts = line.trim().split(Regex("\\s+")).drop(1).mapNotNull { it.toLongOrNull() }
        if (parts.size < 5) return null
        val idle = parts[3] + parts.getOrElse(4) { 0L } // idle + iowait
        val total = parts.sum()
        if (total <= 0) return null
        String.format("%.0f%% busy since boot (%d cores)", (total - idle) * 100.0 / total,
            Runtime.getRuntime().availableProcessors())
    } catch (_: Exception) {
        null
    }

    /** Per-cluster scaling_cur_freq (kHz -> MHz), best effort; SELinux may block reads. */
    fun frequencies(): String? = try {
        val cpus = 0 until Runtime.getRuntime().availableProcessors()
        val freqs = cpus.mapNotNull { i ->
            val f = File("/sys/devices/system/cpu/cpu$i/cpufreq/scaling_cur_freq")
            if (f.canRead()) f.readText().trim().toLongOrNull()?.div(1000) else null
        }
        if (freqs.isEmpty()) return null
        "min ${freqs.min()} MHz · max ${freqs.max()} MHz (${freqs.size}/${cpus.count()} cores readable)"
    } catch (_: Exception) {
        null
    }
}

object ThermalProbe {
    /**
     * Best-effort device temperature from /sys/class/thermal zones (millidegrees).
     * Returns null when the zones are not readable by the app (SELinux policies
     * vary by OEM) - the UI then honestly reports "unavailable".
     */
    fun bestEffortCelsius(): Double? = try {
        val dir = File("/sys/class/thermal")
        if (!dir.isDirectory) return null
        dir.listFiles()
            ?.filter { it.name.startsWith("thermal_zone") }
            ?.mapNotNull { zone ->
                val tempFile = File(zone, "temp")
                if (!tempFile.canRead()) return@mapNotNull null
                tempFile.readText().trim().toDoubleOrNull()
            }
            ?.maxOrNull()
            ?.let { it / 1000.0 }
    } catch (_: Exception) {
        null
    }
}