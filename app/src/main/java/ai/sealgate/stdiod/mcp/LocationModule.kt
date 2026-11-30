package ai.sealgate.stdiod.mcp

import ai.sealgate.stdiod.LocationSettings
import android.annotation.SuppressLint
import android.content.Context
import android.location.LocationManager
import android.os.SystemClock
import androidx.core.location.LocationManagerCompat
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class LocationModule(private val context: Context) : BaseMcpModule() {
    override val name = "location"
    private val manager = context.getSystemService(LocationManager::class.java)

    override fun toolDescriptors(): JsonElement = buildJsonArray {
        add(toolDescriptor("location_status", "Check Mobile Bash location sharing and Android permission."))
        add(toolDescriptor("location_last", "Read a recent cached approximate location."))
    }

    override fun callTool(id: JsonElement, toolName: String, arguments: JsonObject): JsonObject {
        val enabled = LocationSettings.isEnabled(context)
        val permitted = LocationSettings.hasPermission(context)
        val deviceLocationEnabled = LocationManagerCompat.isLocationEnabled(manager)
        val result = when (toolName) {
            "location_status" -> buildJsonObject {
                put("sharing_enabled", enabled)
                put("permission_granted", permitted)
                put("device_location_enabled", deviceLocationEnabled)
            }
            "location_last" -> {
                if (!enabled || !permitted || !deviceLocationEnabled) {
                    return JsonRpc.textToolResult(
                        id, "Enable Location sharing and grant approximate location in Seal Gate Tunnel.", isError = true,
                    )
                }
                try {
                    latestFix()
                } catch (_: SecurityException) {
                    return JsonRpc.textToolResult(id, "Android denied location access. Open Seal Gate Tunnel and check its location permission.", isError = true)
                } ?: return JsonRpc.textToolResult(
                    id, "Android has no recent cached location. Open Seal Gate Tunnel and try again.", isError = true,
                )
            }
            else -> return JsonRpc.textToolResult(id, "Unknown location command.", isError = true)
        }
        return JsonRpc.textToolResult(id, result.toString())
    }

    @SuppressLint("MissingPermission") // callTool verifies the coarse permission immediately before reading.
    private fun latestFix(): JsonObject? {
        val location = manager.getProviders(true)
            .mapNotNull { provider ->
                try {
                    manager.getLastKnownLocation(provider)
                } catch (_: IllegalArgumentException) {
                    null // The provider can disappear between discovery and the read.
                } catch (_: SecurityException) {
                    null // Some providers require precise location on older Android devices.
                }
            }
            .maxByOrNull { it.elapsedRealtimeNanos } ?: return null
        val ageMs = (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000
        if (ageMs !in 0..MAX_FIX_AGE_MS ||
            !LocationSettings.isEnabled(context) ||
            !LocationSettings.hasPermission(context)
        ) return null
        return buildJsonObject {
            put("latitude", location.latitude)
            put("longitude", location.longitude)
            put("accuracy_m", location.accuracy)
            put("age_ms", ageMs)
        }
    }

    private companion object {
        const val MAX_FIX_AGE_MS = 5 * 60 * 1_000L
    }
}
