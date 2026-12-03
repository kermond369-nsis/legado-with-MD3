package io.legado.app.help.readaloud.mimo

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.help.readaloud.playback.cloudTtsHttpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import splitties.init.appCtx
import java.io.File
import java.io.FileOutputStream

data class MimoVoiceDesignSample(
    val mp3Bytes: ByteArray,
    val durationMs: Long,
    val bitrateKbps: Int,
    val sampleRate: Int,
    val channels: Int,
    val sha256: String,
    val trimmedToLimit: Boolean,
)

data class MimoSavedVoiceSample(
    val file: File,
    val filePath: String,
    val durationMs: Long,
    val fileBytes: Long,
    val sha256: String,
)

/**
 * 封装 `mimo-v2.5-tts-voicedesign` 角色音色生成与本地定妆参考音频落盘：
 * - 强制 `stream: false` + `audio: { format: "mp3" }`（Phase 0 实锤 `stream: true` 为假流式）；
 * - 绝不传 `audio.voice`，绝不添加音频标签，自动剥离音色白描中的语速词；
 * - 试音词默认 15 字 `"夜深风雪大，先坐下喝口热茶吧。"`，直出 ~28KB 49kbps mono MP3，零端侧编码；
 * - 超过 9s 时按 MPEG Layer III 帧边界无损截断；
 * - 锁定音色原子落盘至 `filesDir/voice_clones/<bookHash>/<charKey>.mp3` 并返回 SHA-256。
 */
class MimoVoiceDesignClient(
    private val filesDirProvider: () -> File = { appCtx.filesDir },
    private val httpClient: OkHttpClient = cloudTtsHttpClient,
    private val rateLimiterProvider: (String, Int) -> MimoRateLimiter = MimoResilienceHub::rateLimiterFor,
) {
    suspend fun designVoiceSample(
        engine: CloudTtsEngine,
        voicePrompt: String,
        auditionText: String = MimoProtocolHelper.DEFAULT_AUDITION_TEXT,
    ): MimoVoiceDesignSample = withContext(Dispatchers.IO) {
        if (engine.apiKey.isBlank()) {
            throw MimoRequestException(MimoFailureKind.AUTH, message = "MiMo API Key 不能为空")
        }
        val cleanPrompt = MimoProtocolHelper.stripSpeedWords(voicePrompt)
        if (cleanPrompt.isBlank()) {
            throw MimoRequestException(MimoFailureKind.BAD_REQUEST, message = "音色描述不能为空")
        }
        val cleanAudition = MimoProtocolHelper.formatAssistantText(
            text = auditionText.ifBlank { MimoProtocolHelper.DEFAULT_AUDITION_TEXT },
            allowTags = false,
        ).ifBlank { MimoProtocolHelper.DEFAULT_AUDITION_TEXT }

        val options = MimoTtsOptions.parse(engine.optionsJson)
        val endpoint = MimoProtocolHelper.resolveEndpoint(
            apiKey = engine.apiKey,
            configuredBaseUrl = engine.baseUrl,
            keyKindOption = options.resolvedKeyKind,
        )
        endpoint.mismatchError?.let { error ->
            throw MimoRequestException(MimoFailureKind.BAD_REQUEST, message = error)
        }

        val limiter = rateLimiterProvider(engine.id, options.maxRpm)
        limiter.updateMaxRpm(options.maxRpm)
        limiter.acquire()

        val payload = buildVoiceDesignPayload(cleanPrompt, cleanAudition)
        val httpRequest = Request.Builder()
            .url(endpoint.chatCompletionsUrl)
            .header(
                MimoProtocolHelper.HEADER_AUTHORIZATION,
                MimoProtocolHelper.bearerAuthHeaderValue(engine.apiKey),
            )
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val rawMp3 = MimoCallRunner.executeWithRetry(
            client = httpClient,
            request = httpRequest,
            attemptTimeoutMs = options.attemptTimeoutMs,
            maxRetries = options.maxRetries,
        ) { response ->
            val bodyStr = response.body.string()
            MimoProtocolHelper.extractNonStreamingAudioBytes(bodyStr)
                ?: throw MimoRequestException(
                    kind = MimoFailureKind.EMPTY_AUDIO,
                    message = "MiMo voicedesign 未返回音频数据",
                )
        }

        val initialInspection = MimoProtocolHelper.inspectMp3(rawMp3)
        if (!initialInspection.valid) {
            throw MimoRequestException(
                kind = MimoFailureKind.EMPTY_AUDIO,
                message = "MiMo voicedesign 返回的音频不是有效的 MP3 帧流",
            )
        }

        val trimmed = initialInspection.durationMs > MimoProtocolHelper.MAX_REFERENCE_AUDIO_MS
        val finalMp3 = if (trimmed) {
            MimoProtocolHelper.trimMp3ToMaxDuration(rawMp3, MimoProtocolHelper.MAX_REFERENCE_AUDIO_MS)
        } else {
            rawMp3
        }
        val finalInspection = if (trimmed) MimoProtocolHelper.inspectMp3(finalMp3) else initialInspection

        MimoVoiceDesignSample(
            mp3Bytes = finalMp3,
            durationMs = finalInspection.durationMs,
            bitrateKbps = finalInspection.bitrateKbps,
            sampleRate = finalInspection.sampleRate,
            channels = finalInspection.channels,
            sha256 = MimoProtocolHelper.sha256Hex(finalMp3),
            trimmedToLimit = trimmed,
        )
    }

    fun saveCandidateMp3(
        bookUrl: String,
        characterKey: String,
        candidateId: String,
        mp3Bytes: ByteArray,
    ): MimoSavedVoiceSample {
        require(mp3Bytes.isNotEmpty()) { "候选音频不能为空" }
        val normalized = normalizeReferenceMp3(mp3Bytes)
        val inspection = MimoProtocolHelper.inspectMp3(normalized)
        val dir = File(bookCloneDir(bookUrl), "candidates")
        val target = File(dir, "${safeFileKey(characterKey)}_${safeFileKey(candidateId)}.mp3")
        writeAtomically(target, normalized)
        return MimoSavedVoiceSample(
            file = target,
            filePath = target.absolutePath,
            durationMs = inspection.durationMs,
            fileBytes = target.length(),
            sha256 = MimoProtocolHelper.sha256Hex(normalized),
        )
    }

    fun promoteToLockedSample(
        bookUrl: String,
        characterKey: String,
        sourceFile: File,
    ): MimoSavedVoiceSample {
        require(sourceFile.isFile && sourceFile.length() > 0L) {
            "候选参考音频不存在或为空：${sourceFile.name}"
        }
        val rawBytes = sourceFile.readBytes()
        val normalized = normalizeReferenceMp3(rawBytes)
        val inspection = MimoProtocolHelper.inspectMp3(normalized)
        val target = lockedSampleFile(bookUrl, characterKey)
        writeAtomically(target, normalized)
        return MimoSavedVoiceSample(
            file = target,
            filePath = target.absolutePath,
            durationMs = inspection.durationMs,
            fileBytes = target.length(),
            sha256 = MimoProtocolHelper.sha256Hex(normalized),
        )
    }

    fun lockedSampleFile(bookUrl: String, characterKey: String): File =
        File(bookCloneDir(bookUrl), "${safeFileKey(characterKey)}.mp3")

    fun deleteCharacterCandidates(bookUrl: String, characterKey: String) {
        val dir = File(bookCloneDir(bookUrl), "candidates")
        if (!dir.isDirectory) return
        val prefix = "${safeFileKey(characterKey)}_"
        dir.listFiles()?.forEach { file ->
            if (file.name.startsWith(prefix)) file.delete()
        }
    }

    fun deleteBookSamples(bookUrl: String) {
        bookCloneDir(bookUrl).deleteRecursively()
    }

    internal fun buildVoiceDesignPayload(voicePrompt: String, auditionText: String): String {
        val messages = JsonArray().apply {
            add(JsonObject().apply {
                addProperty("role", "user")
                addProperty("content", voicePrompt)
            })
            add(JsonObject().apply {
                addProperty("role", "assistant")
                addProperty("content", auditionText)
            })
        }
        val audio = JsonObject().apply {
            addProperty("format", "mp3")
        }
        return JsonObject().apply {
            addProperty("model", MimoProtocolHelper.MODEL_TTS_VOICE_DESIGN)
            add("messages", messages)
            add("audio", audio)
            addProperty("stream", false)
        }.toString()
    }

    private fun normalizeReferenceMp3(bytes: ByteArray): ByteArray {
        val inspection = MimoProtocolHelper.inspectMp3(bytes)
        if (!inspection.valid) return bytes
        return if (inspection.durationMs > MimoProtocolHelper.MAX_REFERENCE_AUDIO_MS) {
            MimoProtocolHelper.trimMp3ToMaxDuration(bytes, MimoProtocolHelper.MAX_REFERENCE_AUDIO_MS)
        } else {
            bytes
        }
    }

    private fun bookCloneDir(bookUrl: String): File {
        val bookHash = MimoProtocolHelper.sha256Hex(bookUrl).take(16)
        return File(File(filesDirProvider(), VOICE_CLONES_DIR), bookHash)
    }

    private fun safeFileKey(raw: String): String {
        val ascii = NON_ASCII_KEY_CHARS.replace(raw.trim(), "").take(20)
        val hash = MimoProtocolHelper.sha256Hex(raw.trim()).take(10)
        return if (ascii.isNotEmpty()) "${ascii}_$hash" else "char_$hash"
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val part = File(parent, "${target.name}.part")
        try {
            FileOutputStream(part).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
            }
        } finally {
            if (part.exists()) part.delete()
        }
    }

    companion object {
        private const val VOICE_CLONES_DIR = "voice_clones"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        internal val NON_ASCII_KEY_CHARS = Regex("[^A-Za-z0-9_-]")
    }
}
