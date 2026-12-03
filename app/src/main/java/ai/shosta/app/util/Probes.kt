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