package io.legado.app.help.readaloud.mimo

import com.google.gson.JsonParser
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import okio.BufferedSource
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

/** 允许 https:// 远程地址，或本机回环 http://localhost / 127.0.0.1 / [::1]（供自建回环服务及单测）。 */
object EndpointUrlPolicy {
    private val LOOPBACK_HTTP = Regex("""(?i)^http://(localhost|127\.0\.0\.1|\[::1\])(:\d+)?(/.*)?$""")

    internal fun regexPatterns(): Map<String, String> = mapOf(
        "EndpointUrlPolicy.LOOPBACK_HTTP" to LOOPBACK_HTTP.pattern,
    )

    fun isAllowed(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.startsWith("https://", ignoreCase = true) && trimmed.length > "https://".length) {
            return true
        }
        return LOOPBACK_HTTP.matches(trimmed)
    }
}

/**
 * 错误文本脱敏与截断，防止 Authorization / api-key / sk- / tp- / ttp- 密钥泄露到日志或弹窗。
 *
 * 所有正则严格避开 Android ICU4C 字符类禁忌（禁止字符类内出现 `[:` / `:]` / `--` / `&&`）。
 */
object ErrorSanitizer {
    private val SENSITIVE_BEARER = Regex("""(?i)Bearer\s+[A-Za-z0-9:._\-+=/]+""")
    private val SENSITIVE_HEADER_KEY = Regex("""(?i)(api[-_]?key\s*(?:=|:)\s*["']?)[A-Za-z0-9:._\-+=/]+""")
    private val SENSITIVE_PREFIX_KEY = Regex("""(?i)\b(?:sk|ttp|tp)-[A-Za-z0-9_\-]{4,}""")
    private val WHITESPACE = Regex("""\s+""")

    internal fun regexPatterns(): Map<String, String> = mapOf(
        "ErrorSanitizer.SENSITIVE_BEARER" to SENSITIVE_BEARER.pattern,
        "ErrorSanitizer.SENSITIVE_HEADER_KEY" to SENSITIVE_HEADER_KEY.pattern,
        "ErrorSanitizer.SENSITIVE_PREFIX_KEY" to SENSITIVE_PREFIX_KEY.pattern,
        "ErrorSanitizer.WHITESPACE" to WHITESPACE.pattern,
    )

    fun sanitize(raw: String?, maxLen: Int = 240): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return ""
        val limit = maxLen.coerceAtLeast(1)
        return runCatching {
            text
                .replace(SENSITIVE_BEARER, "Bearer ***")
                .replace(SENSITIVE_HEADER_KEY, "$1***")
                .replace(SENSITIVE_PREFIX_KEY, "***")
                .replace(WHITESPACE, " ")
                .trim()
                .take(limit)
        }.getOrElse {
            text.take(limit)
        }
    }
}

data class MimoEndpointResolution(
    val baseUrl: String,
    val detectedKeyKind: MimoKeyKind,
    val effectiveKeyKind: MimoKeyKind,
    val warning: String? = null,
    val mismatchError: String? = null,
) {
    val chatCompletionsUrl: String
        get() = "${baseUrl.trimEnd('/')}/chat/completions"
}

data class MimoPresetVoice(
    val id: String,
    val displayName: String,
    val locale: String,
    val gender: String,
    val ageBand: String,
    val description: String,
) {
    fun toDescriptor(): CloudTtsVoiceDescriptor = CloudTtsVoiceDescriptor(
        id = id,
        displayName = displayName,
        locale = locale,
        gender = gender,
        styles = MimoProtocolHelper.EMOTION_STYLES,
        sampleRate = MimoProtocolHelper.DEFAULT_SAMPLE_RATE,
    )
}

data class Mp3InspectionResult(
    val valid: Boolean,
    val durationMs: Long,
    val bitrateKbps: Int,
    val sampleRate: Int,
    val channels: Int,
    val frameCount: Int = 0,
)

sealed class SseAudioEvent {
    data class AudioChunk(val bytes: ByteArray) : SseAudioEvent()
    data object Done : SseAudioEvent()
    data object Ignore : SseAudioEvent()
}

/**
 * SSE 流式 PCM16 2-byte 帧对齐器：防止单个 Base64 分块解码出奇数字节导致左右半采样错位爆音。
 */
class Pcm16ByteAligner {
    private var carry: Byte? = null

    fun align(chunk: ByteArray): ByteArray {
        if (chunk.isEmpty()) return ByteArray(0)
        val combined = carry?.let { prev ->
            carry = null
            ByteArray(chunk.size + 1).also { out ->
                out[0] = prev
                System.arraycopy(chunk, 0, out, 1, chunk.size)
            }
        } ?: chunk
        if (combined.size % 2 != 0) {
            carry = combined[combined.size - 1]
            return if (combined.size == 1) ByteArray(0) else combined.copyOfRange(0, combined.size - 1)
        }
        return combined
    }

    fun hasCarry(): Boolean = carry != null

    fun reset() {
        carry = null
    }
}

object MimoProtocolHelper {
    const val HEADER_AUTHORIZATION = "Authorization"
    const val PAYG_BASE_URL = "https://api.xiaomimimo.com/v1"
    const val TOKEN_PLAN_BASE_URL = "https://token-plan-cn.xiaomimimo.com/v1"
    const val PAYG_HOST = "api.xiaomimimo.com"
    const val TOKEN_PLAN_HOST = "token-plan-cn.xiaomimimo.com"

    const val MODEL_TTS_PRESET = "mimo-v2.5-tts"
    const val MODEL_TTS_VOICE_DESIGN = "mimo-v2.5-tts-voicedesign"
    const val MODEL_TTS_VOICE_CLONE = "mimo-v2.5-tts-voiceclone"

    const val DEFAULT_SAMPLE_RATE = 24_000
    const val DEFAULT_VOICE_ID = "mimo_default"
    const val DEFAULT_AUDITION_TEXT = "夜深风雪大，先坐下喝口热茶吧。"
    const val MAX_REFERENCE_AUDIO_MS = 9_000L

    private const val WAV_HEADER_SIZE = 44

    val EMOTION_STYLES: List<String> = listOf("开心", "悲伤", "愤怒", "惊讶", "恐惧", "厌恶", "小声", "平静")

    /**
     * 官方预置音色目录（含默认音色 + 8 个带性别/年龄标签的官方预置音色）。
     */
    val OFFICIAL_PRESET_VOICES: List<MimoPresetVoice> = listOf(
        MimoPresetVoice("mimo_default", "MiMo 默认", "", "", "general", "官方默认通用音色"),
        MimoPresetVoice("冰糖", "冰糖", "zh-CN", "Female", "young", "清甜灵动青年女声"),
        MimoPresetVoice("茉莉", "茉莉", "zh-CN", "Female", "adult", "温润知性女声"),
        MimoPresetVoice("苏打", "苏打", "zh-CN", "Male", "young", "清爽明快青年男声"),
        MimoPresetVoice("白桦", "白桦", "zh-CN", "Male", "adult", "沉稳磁性质感男声"),
        MimoPresetVoice("Mia", "Mia", "en", "Female", "young", "Youthful English female voice"),
        MimoPresetVoice("Chloe", "Chloe", "en", "Female", "adult", "Warm English female voice"),
        MimoPresetVoice("Milo", "Milo", "en", "Male", "young", "Energetic English male voice"),
        MimoPresetVoice("Dean", "Dean", "en", "Male", "adult", "Steady English male voice"),
    )

    val OFFICIAL_PRESET_VOICE_DESCRIPTORS: List<CloudTtsVoiceDescriptor> =
        OFFICIAL_PRESET_VOICES.map(MimoPresetVoice::toDescriptor)

    val WHITELISTED_AUDIO_TAGS: Set<String> = linkedSetOf(
        "[轻笑]",
        "[叹气]",
        "[吸气]",
        "[哽咽]",
        "[抽泣]",
        "[笑声]",
        "[咳嗽]",
        "[清嗓]",
        "[耳语]",
    )

    private val BARE_TAG_MAP: Map<String, String> = WHITELISTED_AUDIO_TAGS.associateBy {
        it.removePrefix("[").removeSuffix("]")
    }

    private val SPEED_PATTERNS = listOf(
        Regex("""(?:语速|说话速度|朗读速度)(?:稍微|略微|比较|较为|偏|很|极|非常|适当)?(?:加快|放慢|减慢|提速|降速|变快|变慢|快一点|慢一点|快一些|慢一些|较快|偏快|很快|极快|稍快|较慢|偏慢|很慢|稍慢|适中|中等|匀速|缓慢|急促|轻快|快|慢)"""),
        Regex("""(?:适当|稍微|略微)?(?:放慢|加快|提高|降低|调整|控制)(?:一下)?语速"""),
        Regex("""(?:说得|念得|读得)(?:稍微|略微|比较|很|非常)?(?:快|慢)(?:一点|一些)?"""),
        Regex("""\d+(?:\.\d+)?\s*(?:倍速|x\s*语速|X\s*语速)"""),
        Regex("""(?:快速|慢速|倍速|极速|高速|低速)地?(?=朗读|说话|念|读|表达|语气|$|[，。、；,!?.])"""),
        Regex("""(?i)\b(?:fast|slow|quick|rapid|brisk|sluggish|moderate|normal)\s+(?:pace|speed|tempo|delivery|speaking\s+rate|speech\s+rate)\b"""),
        Regex("""(?i)\b(?:speak|talk|read|deliver)\s+(?:much\s+|slightly\s+)?(?:faster|slower|quickly|slowly|rapidly)\b"""),
        Regex("""(?i)\b(?:speech|speaking)\s+rate\s*(?:=|:)?\s*\d+(?:\.\d+)?x?\b"""),
    )

    private val REDUNDANT_SEPARATORS = Regex("""[，、；,;]{2,}""")
    private val EDGE_SEPARATORS = Regex("""^[，、；,;\s]+|[，、；,;\s]+$""")
    private val MULTI_SPACE = Regex("""\s{2,}""")
    private val INLINE_TAG_OR_STYLE = Regex("""^(\([^)]*\)|\[[^\]]*\])+\s*""")
    private val ANY_SQUARE_TAG = Regex("""\[[^\]]*\]""")
    private val WHITESPACE_CHARS = Regex("""\s+""")

    internal fun regexPatterns(): Map<String, String> = buildMap {
        putAll(EndpointUrlPolicy.regexPatterns())
        putAll(ErrorSanitizer.regexPatterns())
        SPEED_PATTERNS.forEachIndexed { idx, regex ->
            put("MimoProtocolHelper.SPEED_PATTERNS[$idx]", regex.pattern)
        }
        put("MimoProtocolHelper.REDUNDANT_SEPARATORS", REDUNDANT_SEPARATORS.pattern)
        put("MimoProtocolHelper.EDGE_SEPARATORS", EDGE_SEPARATORS.pattern)
        put("MimoProtocolHelper.MULTI_SPACE", MULTI_SPACE.pattern)
        put("MimoProtocolHelper.INLINE_TAG_OR_STYLE", INLINE_TAG_OR_STYLE.pattern)
        put("MimoProtocolHelper.ANY_SQUARE_TAG", ANY_SQUARE_TAG.pattern)
        put("MimoProtocolHelper.WHITESPACE_CHARS", WHITESPACE_CHARS.pattern)
    }

    private val MPEG1_L3_BITRATES = intArrayOf(
        0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0
    )
    private val MPEG2_L3_BITRATES = intArrayOf(
        0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0
    )
    private val MPEG1_SAMPLE_RATES = intArrayOf(44_100, 48_000, 32_000, 0)
    private val MPEG2_SAMPLE_RATES = intArrayOf(22_050, 24_000, 16_000, 0)
    private val MPEG25_SAMPLE_RATES = intArrayOf(11_025, 12_000, 8_000, 0)

    fun bearerAuthHeaderValue(apiKey: String): String = "Bearer ${apiKey.trim()}"

    fun detectKeyKind(apiKey: String): MimoKeyKind {
        val lower = apiKey.trim().lowercase(Locale.ROOT)
        return when {
            lower.startsWith("tp-") || lower.startsWith("ttp-") -> MimoKeyKind.TOKEN_PLAN
            lower.startsWith("sk-") -> MimoKeyKind.PAYG
            else -> MimoKeyKind.AUTO
        }
    }

    fun isTokenPlanKey(apiKey: String): Boolean = detectKeyKind(apiKey) == MimoKeyKind.TOKEN_PLAN

    fun isPaygKey(apiKey: String): Boolean = detectKeyKind(apiKey) == MimoKeyKind.PAYG

    fun defaultBaseUrlForKey(apiKey: String, keyKindOption: MimoKeyKind = MimoKeyKind.AUTO): String {
        val effective = when {
            keyKindOption != MimoKeyKind.AUTO -> keyKindOption
            isTokenPlanKey(apiKey) -> MimoKeyKind.TOKEN_PLAN
            else -> MimoKeyKind.PAYG
        }
        return if (effective == MimoKeyKind.TOKEN_PLAN) TOKEN_PLAN_BASE_URL else PAYG_BASE_URL
    }

    /**
     * 检测密钥前缀与指定 Base URL 是否发生官方域名错配（混用会 401）。
     * 返回 null 表示兼容；返回非空字符串表示错配说明。
     */
    fun detectEndpointMismatch(apiKey: String, baseUrl: String): String? {
        val trimmedUrl = normalizeBaseUrl(baseUrl)
        if (trimmedUrl.isEmpty()) return null
        val host = extractHost(trimmedUrl) ?: return null
        val detected = detectKeyKind(apiKey)
        if (detected == MimoKeyKind.TOKEN_PLAN && host.equals(PAYG_HOST, ignoreCase = true)) {
            return "Token Plan 密钥（tp-/ttp-）不能访问按量端点 $PAYG_HOST，请使用 $TOKEN_PLAN_BASE_URL"
        }
        if (detected == MimoKeyKind.PAYG && host.equals(TOKEN_PLAN_HOST, ignoreCase = true)) {
            return "按量计费密钥（sk-）不能访问 Token Plan 端点 $TOKEN_PLAN_HOST，请使用 $PAYG_BASE_URL"
        }
        return null
    }

    /**
     * 根据密钥前缀、用户配置 Base URL 与 KeyKind 推导最终请求端点并执行安全/错配校验。
     * 当 [autoCorrectOfficialHost] 为 true 且 `keyKindOption == AUTO` 时，若用户在默认官方域名下粘贴了另一套密钥，
     * 会自动路由到匹配的官方域名并给出 [MimoEndpointResolution.warning]。
     */
    fun resolveEndpoint(
        apiKey: String,
        configuredBaseUrl: String = "",
        keyKindOption: MimoKeyKind = MimoKeyKind.AUTO,
        autoCorrectOfficialHost: Boolean = true,
    ): MimoEndpointResolution {
        val detected = detectKeyKind(apiKey)
        val effective = when {
            keyKindOption != MimoKeyKind.AUTO -> keyKindOption
            detected != MimoKeyKind.AUTO -> detected
            else -> MimoKeyKind.PAYG
        }

        if (keyKindOption != MimoKeyKind.AUTO && detected != MimoKeyKind.AUTO && keyKindOption != detected) {
            val expectedBase = if (detected == MimoKeyKind.TOKEN_PLAN) TOKEN_PLAN_BASE_URL else PAYG_BASE_URL
            return MimoEndpointResolution(
                baseUrl = expectedBase,
                detectedKeyKind = detected,
                effectiveKeyKind = effective,
                mismatchError = "密钥类型（${detected.storageValue}）与所选线路（${keyKindOption.storageValue}）不一致，混用会触发 HTTP 401",
            )
        }

        val normalizedUrl = normalizeBaseUrl(configuredBaseUrl)
        if (normalizedUrl.isEmpty()) {
            return MimoEndpointResolution(
                baseUrl = if (effective == MimoKeyKind.TOKEN_PLAN) TOKEN_PLAN_BASE_URL else PAYG_BASE_URL,
                detectedKeyKind = detected,
                effectiveKeyKind = effective,
            )
        }

        if (!EndpointUrlPolicy.isAllowed(normalizedUrl)) {
            return MimoEndpointResolution(
                baseUrl = normalizedUrl,
                detectedKeyKind = detected,
                effectiveKeyKind = effective,
                mismatchError = "不安全的端点地址：仅允许 https:// 或本机回环 http://localhost/127.0.0.1",
            )
        }

        val mismatch = detectEndpointMismatch(apiKey, normalizedUrl)
        if (mismatch != null) {
            if (autoCorrectOfficialHost && keyKindOption == MimoKeyKind.AUTO) {
                val corrected = if (detected == MimoKeyKind.TOKEN_PLAN) TOKEN_PLAN_BASE_URL else PAYG_BASE_URL
                return MimoEndpointResolution(
                    baseUrl = corrected,
                    detectedKeyKind = detected,
                    effectiveKeyKind = detected,
                    warning = "已按密钥前缀自动切换端点至 $corrected",
                )
            }
            return MimoEndpointResolution(
                baseUrl = normalizedUrl,
                detectedKeyKind = detected,
                effectiveKeyKind = effective,
                mismatchError = mismatch,
            )
        }

        return MimoEndpointResolution(
            baseUrl = normalizedUrl,
            detectedKeyKind = detected,
            effectiveKeyKind = effective,
        )
    }

    fun pickFallbackPresetVoice(gender: String?, ageBand: String? = null): String {
        val g = gender?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val age = ageBand?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val isYoung = age.contains("young") || age.contains("teen") || age.contains("child") ||
            age.contains("少") || age.contains("青") || age.contains("幼") || age.contains("童")
        return when {
            g == "female" || g == "f" || g.contains("女") -> if (isYoung) "冰糖" else "茉莉"
            g == "male" || g == "m" || g.contains("男") -> if (isYoung) "苏打" else "白桦"
            else -> DEFAULT_VOICE_ID
        }
    }

    fun sanitizeAudioTags(tags: List<String>, maxTags: Int = 2): List<String> {
        if (tags.isEmpty() || maxTags <= 0) return emptyList()
        val result = ArrayList<String>(minOf(tags.size, maxTags))
        for (raw in tags) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            val normalized = when {
                trimmed in WHITELISTED_AUDIO_TAGS -> trimmed
                else -> BARE_TAG_MAP[trimmed.removePrefix("[").removeSuffix("]")]
            } ?: continue
            if (normalized !in result) {
                result += normalized
                if (result.size >= maxTags) break
            }
        }
        return result
    }

    fun stripSpeedWords(text: String): String {
        if (text.isBlank()) return ""
        var cleaned = text.trim()
        for (pattern in SPEED_PATTERNS) {
            cleaned = pattern.replace(cleaned, "")
        }
        cleaned = REDUNDANT_SEPARATORS.replace(cleaned, "，")
        cleaned = MULTI_SPACE.replace(cleaned, " ")
        cleaned = EDGE_SEPARATORS.replace(cleaned, "")
        return cleaned.trim()
    }

    /**
     * 拼装发送给 MiMo TTS `assistant.content` 的文本（绝不修改源 `cue.text`）。
     * 当 [allowTags] 为 false（如 `voicedesign`）时强制剥离标签，保证零误读与协议合规。
     */
    fun formatAssistantText(
        text: String,
        style: String = "",
        audioTags: List<String> = emptyList(),
        allowTags: Boolean = true,
    ): String {
        val cleanText = text.trim()
        if (!allowTags) {
            return ANY_SQUARE_TAG.replace(INLINE_TAG_OR_STYLE.replace(cleanText, ""), "").trim()
        }
        val safeTags = sanitizeAudioTags(audioTags)
        if (safeTags.isNotEmpty()) {
            val missingPrefixTags = safeTags.filterNot { cleanText.startsWith(it) }
            return if (missingPrefixTags.isNotEmpty()) {
                missingPrefixTags.joinToString("") + cleanText
            } else {
                cleanText
            }
        }
        val safeStyle = style.trim()
        return if (safeStyle.isNotEmpty() && !cleanText.startsWith("($safeStyle)")) {
            "($safeStyle)$cleanText"
        } else {
            cleanText
        }
    }

    fun parseSseLine(line: String): SseAudioEvent {
        val trimmed = line.trim()
        if (!trimmed.startsWith("data:")) return SseAudioEvent.Ignore
        val payload = trimmed.removePrefix("data:").trim()
        if (payload.isEmpty()) return SseAudioEvent.Ignore
        if (payload == "[DONE]") return SseAudioEvent.Done
        val base64 = runCatching {
            val root = JsonParser.parseString(payload).asJsonObject
            val choices = root.getAsJsonArray("choices") ?: return@runCatching null
            if (choices.size() == 0) return@runCatching null
            val delta = choices.get(0).asJsonObject.getAsJsonObject("delta") ?: return@runCatching null
            val audio = delta.getAsJsonObject("audio") ?: return@runCatching null
            audio.get("data")?.takeIf { it.isJsonPrimitive }?.asString
        }.getOrNull()
        if (base64.isNullOrBlank()) return SseAudioEvent.Ignore
        val bytes = decodeBase64(base64) ?: return SseAudioEvent.Ignore
        return if (bytes.isEmpty()) SseAudioEvent.Ignore else SseAudioEvent.AudioChunk(bytes)
    }

    fun decodeSsePcm16Stream(
        source: BufferedSource,
        isCancelled: () -> Boolean = { false },
        onFirstChunk: () -> Unit = {},
    ): ByteArray {
        val pcm = ByteArrayOutputStream()
        val aligner = Pcm16ByteAligner()
        var firstSeen = false
        while (!isCancelled()) {
            val line = source.readUtf8Line() ?: break
            when (val event = parseSseLine(line)) {
                is SseAudioEvent.Done -> break
                is SseAudioEvent.Ignore -> continue
                is SseAudioEvent.AudioChunk -> {
                    val aligned = aligner.align(event.bytes)
                    if (aligned.isNotEmpty()) {
                        if (!firstSeen) {
                            firstSeen = true
                            onFirstChunk()
                        }
                        pcm.write(aligned)
                    }
                }
            }
        }
        return pcm.toByteArray()
    }

    fun extractNonStreamingAudioBase64(jsonBody: String): String? = runCatching {
        val root = JsonParser.parseString(jsonBody).asJsonObject
        val choices = root.getAsJsonArray("choices") ?: return@runCatching null
        if (choices.size() == 0) return@runCatching null
        val message = choices.get(0).asJsonObject.getAsJsonObject("message") ?: return@runCatching null
        val audio = message.getAsJsonObject("audio") ?: return@runCatching null
        audio.get("data")?.takeIf { it.isJsonPrimitive }?.asString?.takeIf { it.isNotBlank() }
    }.getOrNull()

    fun extractNonStreamingAudioBytes(jsonBody: String): ByteArray? {
        val base64 = extractNonStreamingAudioBase64(jsonBody) ?: return null
        return decodeBase64(base64)?.takeIf { it.isNotEmpty() }
    }

    fun decodeBase64(raw: String): ByteArray? = runCatching {
        val cleaned = WHITESPACE_CHARS.replace(raw, "")
        if (cleaned.isEmpty()) return@runCatching null
        Base64.getDecoder().decode(cleaned)
    }.getOrNull()

    fun encodeBase64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun pcm16MonoToWav(pcm: ByteArray, sampleRate: Int = DEFAULT_SAMPLE_RATE): ByteArray {
        val alignedLen = pcm.size - (pcm.size % 2)
        val output = ByteBuffer.allocate(WAV_HEADER_SIZE + alignedLen).order(ByteOrder.LITTLE_ENDIAN)
        output.put("RIFF".toByteArray(Charsets.US_ASCII))
            .putInt(36 + alignedLen)
            .put("WAVE".toByteArray(Charsets.US_ASCII))
        output.put("fmt ".toByteArray(Charsets.US_ASCII))
            .putInt(16)
            .putShort(1.toShort())
            .putShort(1.toShort())
            .putInt(sampleRate)
            .putInt(sampleRate * 2)
            .putShort(2.toShort())
            .putShort(16.toShort())
        output.put("data".toByteArray(Charsets.US_ASCII))
            .putInt(alignedLen)
            .put(pcm, 0, alignedLen)
        return output.array()
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            hex.append(HEX_CHARS[v ushr 4])
            hex.append(HEX_CHARS[v and 0x0F])
        }
        return hex.toString()
    }

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    private data class Mp3Frame(
        val offset: Int,
        val size: Int,
        val bitrateKbps: Int,
        val sampleRate: Int,
        val channels: Int,
        val samplesPerFrame: Int,
        val isXingMetadata: Boolean,
    )

    /**
     * 纯 Kotlin MPEG1 / MPEG2 / MPEG2.5 Layer III 帧头解析。
     */
    fun inspectMp3(bytes: ByteArray): Mp3InspectionResult {
        val frames = parseMp3Frames(bytes)
        val audioFrames = frames.filterNot(Mp3Frame::isXingMetadata)
        if (audioFrames.isEmpty()) {
            return Mp3InspectionResult(
                valid = false,
                durationMs = 0L,
                bitrateKbps = 0,
                sampleRate = 0,
                channels = 0,
                frameCount = 0,
            )
        }
        val first = audioFrames.first()
        var totalSamples = 0L
        var totalAudioBytes = 0L
        for (frame in audioFrames) {
            totalSamples += frame.samplesPerFrame
            totalAudioBytes += frame.size
        }
        val durationMs = (totalSamples * 1_000L) / first.sampleRate
        val avgBitrateKbps = if (durationMs > 0L) {
            ((totalAudioBytes * 8L) / durationMs).toInt().coerceAtLeast(1)
        } else {
            first.bitrateKbps
        }
        return Mp3InspectionResult(
            valid = true,
            durationMs = durationMs,
            bitrateKbps = avgBitrateKbps,
            sampleRate = first.sampleRate,
            channels = first.channels,
            frameCount = audioFrames.size,
        )
    }

    /**
     * 若 MP3 超过 [maxDurationMs]（默认 9s），按 MPEG Layer III 帧边界无损截断，避免半帧损坏。
     */
    fun trimMp3ToMaxDuration(
        bytes: ByteArray,
        maxDurationMs: Long = MAX_REFERENCE_AUDIO_MS,
    ): ByteArray {
        if (maxDurationMs <= 0L || bytes.size < 4) return bytes
        val frames = parseMp3Frames(bytes)
        val audioFrames = frames.filterNot(Mp3Frame::isXingMetadata)
        if (audioFrames.isEmpty()) return bytes
        val sampleRate = audioFrames.first().sampleRate
        var totalSamples = 0L
        for (frame in audioFrames) {
            totalSamples += frame.samplesPerFrame
        }
        val totalDurationMs = (totalSamples * 1_000L) / sampleRate
        if (totalDurationMs <= maxDurationMs) return bytes

        val maxSamples = (maxDurationMs * sampleRate) / 1_000L
        val out = ByteArrayOutputStream()
        var keptSamples = 0L
        for (frame in audioFrames) {
            if (keptSamples > 0L && keptSamples + frame.samplesPerFrame > maxSamples) {
                break
            }
            out.write(bytes, frame.offset, frame.size)
            keptSamples += frame.samplesPerFrame
        }
        return out.toByteArray().takeIf { it.isNotEmpty() } ?: bytes
    }

    private fun parseMp3Frames(bytes: ByteArray): List<Mp3Frame> {
        if (bytes.size < 4) return emptyList()
        var pos = skipLeadingId3v2(bytes)
        val endLimit = trimTrailingId3v1Limit(bytes)
        val frames = ArrayList<Mp3Frame>()

        // 允许跳过开头少量垃圾/填充字节，定位首个有效 MPEG Layer III 同步帧
        val syncScanEnd = minOf(endLimit - 4, pos + 4096)
        while (pos <= syncScanEnd) {
            val first = decodeMp3FrameHeader(bytes, pos, endLimit)
            if (first != null) {
                // 若后续还有字节，校验下一帧同步位或已到达文件尾，避免误命中随机 0xFF 0xE0 字节
                val nextPos = pos + first.size
                val confirmed = nextPos >= endLimit - 4 ||
                    decodeMp3FrameHeader(bytes, nextPos, endLimit) != null
                if (confirmed) break
            }
            pos++
        }

        while (pos <= endLimit - 4) {
            val frame = decodeMp3FrameHeader(bytes, pos, endLimit) ?: break
            frames += frame
            pos += frame.size
        }
        return frames
    }

    private fun skipLeadingId3v2(bytes: ByteArray): Int {
        if (bytes.size < 10) return 0
        if (bytes[0] != 'I'.code.toByte() || bytes[1] != 'D'.code.toByte() || bytes[2] != '3'.code.toByte()) {
            return 0
        }
        val b6 = bytes[6].toInt() and 0x7F
        val b7 = bytes[7].toInt() and 0x7F
        val b8 = bytes[8].toInt() and 0x7F
        val b9 = bytes[9].toInt() and 0x7F
        val tagSize = (b6 shl 21) or (b7 shl 14) or (b8 shl 7) or b9
        val footerSize = if ((bytes[5].toInt() and 0x10) != 0) 10 else 0
        val after = 10 + tagSize + footerSize
        return if (after in 10..bytes.size) after else 0
    }

    private fun trimTrailingId3v1Limit(bytes: ByteArray): Int {
        if (bytes.size >= 128) {
            val start = bytes.size - 128
            if (bytes[start] == 'T'.code.toByte() &&
                bytes[start + 1] == 'A'.code.toByte() &&
                bytes[start + 2] == 'G'.code.toByte()
            ) {
                return start
            }
        }
        return bytes.size
    }

    private fun decodeMp3FrameHeader(bytes: ByteArray, offset: Int, limit: Int): Mp3Frame? {
        if (offset < 0 || offset + 4 > limit) return null
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        val b2 = bytes[offset + 2].toInt() and 0xFF
        val b3 = bytes[offset + 3].toInt() and 0xFF

        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null
        val versionBits = (b1 ushr 3) and 0x03
        if (versionBits == 1) return null // reserved
        val layerBits = (b1 ushr 1) and 0x03
        if (layerBits != 1) return null // Layer III only

        val bitrateIdx = (b2 ushr 4) and 0x0F
        if (bitrateIdx == 0 || bitrateIdx == 15) return null
        val bitrateKbps = if (versionBits == 3) {
            MPEG1_L3_BITRATES[bitrateIdx]
        } else {
            MPEG2_L3_BITRATES[bitrateIdx]
        }
        if (bitrateKbps <= 0) return null

        val sampleRateIdx = (b2 ushr 2) and 0x03
        if (sampleRateIdx == 3) return null
        val sampleRate = when (versionBits) {
            3 -> MPEG1_SAMPLE_RATES[sampleRateIdx]
            2 -> MPEG2_SAMPLE_RATES[sampleRateIdx]
            0 -> MPEG25_SAMPLE_RATES[sampleRateIdx]
            else -> 0
        }
        if (sampleRate <= 0) return null

        val padding = (b2 ushr 1) and 0x01
        val channelMode = (b3 ushr 6) and 0x03
        val channels = if (channelMode == 3) 1 else 2
        val samplesPerFrame = if (versionBits == 3) 1152 else 576
        val frameSize = ((samplesPerFrame / 8) * bitrateKbps * 1_000) / sampleRate + padding
        if (frameSize < 4 || offset + frameSize > limit) return null

        val sideInfoSize = when {
            versionBits == 3 && channels == 1 -> 17
            versionBits == 3 -> 32
            channels == 1 -> 9
            else -> 17
        }
        val xingPos = offset + 4 + sideInfoSize
        val isXing = xingPos + 4 <= offset + frameSize && (
            matchesAscii4(bytes, xingPos, 'X', 'i', 'n', 'g') ||
                matchesAscii4(bytes, xingPos, 'I', 'n', 'f', 'o')
            )

        return Mp3Frame(
            offset = offset,
            size = frameSize,
            bitrateKbps = bitrateKbps,
            sampleRate = sampleRate,
            channels = channels,
            samplesPerFrame = samplesPerFrame,
            isXingMetadata = isXing,
        )
    }

    private fun matchesAscii4(bytes: ByteArray, pos: Int, c0: Char, c1: Char, c2: Char, c3: Char): Boolean =
        bytes[pos] == c0.code.toByte() &&
            bytes[pos + 1] == c1.code.toByte() &&
            bytes[pos + 2] == c2.code.toByte() &&
            bytes[pos + 3] == c3.code.toByte()

    private fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        return if (trimmed.endsWith("/chat/completions", ignoreCase = true)) {
            trimmed.dropLast("/chat/completions".length).trimEnd('/')
        } else {
            trimmed
        }
    }

    private fun extractHost(url: String): String? = runCatching {
        URI(url).host
    }.getOrNull()

    private const val HEX_CHARS = "0123456789abcdef"
}
