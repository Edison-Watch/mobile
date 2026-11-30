package ai.sealgate.stdiod.mcp

import android.content.Context
import android.media.AudioManager
import android.os.Build
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put

class AudioModule(context: Context) : BaseMcpModule() {
    override val name = "audio"
    private val audio = context.getSystemService(AudioManager::class.java)

    override fun toolDescriptors(): JsonElement = buildJsonArray {
        add(toolDescriptor("audio_status", "Read media volume and its supported range."))
        add(
            toolDescriptor(
                "audio_set_volume",
                "Set the Android media volume index.",
                mapOf("index" to buildJsonObject { put("type", "integer") }),
                required = listOf("index"),
            ),
        )
    }

    override fun callTool(id: JsonElement, toolName: String, arguments: JsonObject): JsonObject {
        val stream = AudioManager.STREAM_MUSIC
        val minimum = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            audio.getStreamMinVolume(stream)
        } else {
            0
        }
        val maximum = audio.getStreamMaxVolume(stream)
        val fixed = audio.isVolumeFixed

        when (toolName) {
            "audio_set_volume" -> {
                val index = (arguments["index"] as? JsonPrimitive)?.intOrNull
                if (index == null || index !in minimum..maximum) {
                    return JsonRpc.textToolResult(id, "Media volume index must be in $minimum..$maximum.", isError = true)
                }
                if (fixed) {
                    return JsonRpc.textToolResult(id, "Android reports fixed media volume.", isError = true)
                }
                try {
                    audio.setStreamVolume(stream, index, AudioManager.FLAG_SHOW_UI)
                } catch (_: SecurityException) {
                    return JsonRpc.textToolResult(id, "Android denied the media volume change.", isError = true)
                }
            }
            "audio_status" -> Unit
            else -> return JsonRpc.textToolResult(id, "Unknown audio command.", isError = true)
        }

        val result = buildJsonObject {
            put("index", audio.getStreamVolume(stream))
            put("min_index", minimum)
            put("max_index", maximum)
            put("fixed", fixed)
            put("muted", audio.isStreamMute(stream))
        }
        return JsonRpc.textToolResult(id, result.toString())
    }
}
