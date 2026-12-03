package io.legado.app.help.readaloud.mimo

import androidx.annotation.Keep
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import io.legado.app.utils.GSON

@Keep
enum class MimoKeyKind(val storageValue: String) {
    AUTO("AUTO"),
    PAYG("PAYG"),
    TOKEN_PLAN("TOKEN_PLAN");

    companion object {
        fun fromStorage(raw: String?): MimoKeyKind =
            entries.firstOrNull { it.storageValue.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

@Keep
enum class MimoTransportMode(val storageValue: String) {
    MP3("MP3"),
    HYBRID_FIRST_STREAM_PCM("HYBRID_FIRST_STREAM_PCM");

    companion object {
        fun fromStorage(raw: String?): MimoTransportMode =
            entries.firstOrNull { it.storageValue.equals(raw?.trim(), ignoreCase = true) } ?: MP3
    }
}

/**
 * MiMo TTS 引擎扩展选项，持久化在 `CloudTtsEngineEntity.optionsJson` 中（零 Room Schema 迁移）。
 * 字段键名固定在 [SerializedName] 上以抵抗 R8 混淆。
 */
@Keep
data class MimoTtsOptions(
    @SerializedName("keyKind") val keyKind: String = MimoKeyKind.AUTO.storageValue,
    @SerializedName("transportMode") val transportMode: String = MimoTransportMode.MP3.storageValue,
    @SerializedName("attemptTimeoutMs") val attemptTimeoutMs: Long = DEFAULT_ATTEMPT_TIMEOUT_MS,
    @SerializedName("maxRetries") val maxRetries: Int = DEFAULT_MAX_RETRIES,
    @SerializedName("allowCellularVoiceClone") val allowCellularVoiceClone: Boolean = false,
    @SerializedName("fallbackToSystemTts") val fallbackToSystemTts: Boolean = true,
    @SerializedName("directorModeEnabled") val directorModeEnabled: Boolean = true,
    @SerializedName("autoVoiceDesignEnabled") val autoVoiceDesignEnabled: Boolean = true,
    @SerializedName("maxRpm") val maxRpm: Int = DEFAULT_MAX_RPM,
) {
    val resolvedKeyKind: MimoKeyKind
        get() = MimoKeyKind.fromStorage(keyKind)

    val resolvedTransportMode: MimoTransportMode
        get() = MimoTransportMode.fromStorage(transportMode)

    fun normalized(): MimoTtsOptions = copy(
        keyKind = resolvedKeyKind.storageValue,
        transportMode = resolvedTransportMode.storageValue,
        attemptTimeoutMs = clampAttemptTimeoutMs(attemptTimeoutMs),
        maxRetries = maxRetries.coerceIn(MIN_MAX_RETRIES, MAX_MAX_RETRIES),
        maxRpm = maxRpm.coerceIn(MIN_MAX_RPM, MAX_MAX_RPM),
    )

    companion object {
        const val MIN_ATTEMPT_TIMEOUT_MS = 4_000L
        const val MAX_ATTEMPT_TIMEOUT_MS = 25_000L
        const val DEFAULT_ATTEMPT_TIMEOUT_MS = 9_000L

        const val MIN_MAX_RETRIES = 0
        const val MAX_MAX_RETRIES = 3
        const val DEFAULT_MAX_RETRIES = 1

        const val MIN_MAX_RPM = 5
        const val MAX_MAX_RPM = 200
        const val DEFAULT_MAX_RPM = 50

        fun clampAttemptTimeoutMs(value: Long): Long =
            value.coerceIn(MIN_ATTEMPT_TIMEOUT_MS, MAX_ATTEMPT_TIMEOUT_MS)

        fun parse(json: String?): MimoTtsOptions {
            if (json.isNullOrBlank()) return MimoTtsOptions()
            return runCatching {
                val element = JsonParser.parseString(json)
                if (!element.isJsonObject) return@runCatching MimoTtsOptions()
                val obj = element.asJsonObject
                fun readString(key: String, default: String): String {
                    val v = obj.get(key) ?: return default
                    return if (v.isJsonPrimitive) v.asString.trim().ifBlank { default } else default
                }
                fun readLong(key: String, default: Long): Long {
                    val v = obj.get(key) ?: return default
                    return if (v.isJsonPrimitive) runCatching { v.asLong }.getOrDefault(default) else default
                }
                fun readInt(key: String, default: Int): Int {
                    val v = obj.get(key) ?: return default
                    return if (v.isJsonPrimitive) runCatching { v.asInt }.getOrDefault(default) else default
                }
                fun readBoolean(key: String, default: Boolean): Boolean {
                    val v = obj.get(key) ?: return default
                    return if (v.isJsonPrimitive) runCatching { v.asBoolean }.getOrDefault(default) else default
                }
                MimoTtsOptions(
                    keyKind = readString("keyKind", MimoKeyKind.AUTO.storageValue),
                    transportMode = readString("transportMode", MimoTransportMode.MP3.storageValue),
                    attemptTimeoutMs = readLong("attemptTimeoutMs", DEFAULT_ATTEMPT_TIMEOUT_MS),
                    maxRetries = readInt("maxRetries", DEFAULT_MAX_RETRIES),
                    allowCellularVoiceClone = readBoolean("allowCellularVoiceClone", false),
                    fallbackToSystemTts = readBoolean("fallbackToSystemTts", true),
                    directorModeEnabled = readBoolean("directorModeEnabled", true),
                    autoVoiceDesignEnabled = readBoolean("autoVoiceDesignEnabled", true),
                    maxRpm = readInt("maxRpm", DEFAULT_MAX_RPM),
                ).normalized()
            }.getOrDefault(MimoTtsOptions())
        }

        fun toJson(options: MimoTtsOptions): String = GSON.toJson(options.normalized())
    }
}
