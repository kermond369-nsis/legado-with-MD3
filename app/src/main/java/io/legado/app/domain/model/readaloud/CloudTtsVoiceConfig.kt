package io.legado.app.domain.model.readaloud

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName

/**
 * `traitsJson` 的落盘结构；键名写死在 [SerializedName]，否则 R8 改名后跨版本读不回来。
 */
@Keep
data class CloudTtsVoiceConfig(
    @SerializedName("locale") val locale: String = "",
    @SerializedName("style") val style: String = "",
    @SerializedName("role") val role: String = "",
    @SerializedName("instructions") val instructions: String = "",
    @SerializedName("automaticEmotion") val automaticEmotion: Boolean? = null,
    @SerializedName("characterPersonality") val characterPersonality: Boolean? = null,
    @SerializedName("thoughtPerformance") val thoughtPerformance: Boolean? = null,
    @SerializedName("speed") val speed: Float = 1f,
    @SerializedName("pitch") val pitch: Float = 1f,
    @SerializedName("volume") val volume: Float = 1f,
    @SerializedName("format") val format: String = "mp3",
    @SerializedName("sampleRate") val sampleRate: Int? = null,
    @SerializedName("mimoMode") val mimoMode: String? = null,
    @SerializedName("referenceAudioPath") val referenceAudioPath: String? = null,
    @SerializedName("referenceAudioSha256") val referenceAudioSha256: String? = null,
    @SerializedName("voiceDesignPrompt") val voiceDesignPrompt: String? = null,
    @SerializedName("fallbackPresetVoice") val fallbackPresetVoice: String? = null,
) {
    companion object {
        const val MIMO_MODE_PRESET = "preset"
        const val MIMO_MODE_VOICE_CLONE = "voiceclone"
    }
}
