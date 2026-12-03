package io.legado.app.help.readaloud.playback

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import io.legado.app.domain.model.readaloud.CloudTtsAudio
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.help.readaloud.mimo.MimoCallRunner
import io.legado.app.help.readaloud.mimo.MimoFailureKind
import io.legado.app.help.readaloud.mimo.MimoProtocolHelper
import io.legado.app.help.readaloud.mimo.MimoRateLimiter
import io.legado.app.help.readaloud.mimo.MimoRequestException
import io.legado.app.help.readaloud.mimo.MimoResilienceHub
import io.legado.app.help.readaloud.mimo.MimoTransportMode
import io.legado.app.help.readaloud.mimo.MimoTtsOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import splitties.init.appCtx
import java.io.File

internal class MimoCloudTtsProvider(
    private val httpClientProvider: () -> OkHttpClient = { cloudTtsHttpClient },
    private val isCellularNetwork: () -> Boolean = ::defaultIsCellularNetwork,
    private val rateLimiterProvider: (String, Int) -> MimoRateLimiter = MimoResilienceHub::rateLimiterFor,
) : CloudTtsProvider {
    override val type = CloudTtsProviderType.Mimo

    override fun fetchVoices(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor> =
        MimoProtocolHelper.OFFICIAL_PRESET_VOICE_DESCRIPTORS

    override fun synthesize(
        engine: CloudTtsEngine,
        request: CloudTtsSynthesisRequest,
    ): CloudTtsAudio = runBlocking {
        synthesizeSuspend(engine, request)
    }

    override suspend fun synthesizeSuspend(
        engine: CloudTtsEngine,
        request: CloudTtsSynthesisRequest,
    ): CloudTtsAudio {
        if (engine.apiKey.isBlank()) {
            throw MimoRequestException(MimoFailureKind.AUTH, message = "MiMo API Key 不能为空")
        }
        if (request.text.isBlank()) {
            throw MimoRequestException(MimoFailureKind.BAD_REQUEST, message = "朗读文本不能为空")
        }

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

        val cloneAttempt = resolveVoiceCloneReference(request, options)
        if (cloneAttempt != null) {
            return try {
                limiter.acquire()
                executeVoiceClone(
                    endpointUrl = endpoint.chatCompletionsUrl,
                    apiKey = engine.apiKey,
                    request = request,
                    referenceDataUrl = cloneAttempt,
                    options = options,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: MimoRequestException) {
                // voiceclone 2 次超时/服务端异常后（非鉴权失败、非断网），平滑降级 1 次预置音色
                val shouldTryPresetFallback = e.kind != MimoFailureKind.AUTH &&
                    e.kind != MimoFailureKind.NETWORK &&
                    e.kind != MimoFailureKind.CIRCUIT_OPEN
                if (!shouldTryPresetFallback) throw e
                val fallbackVoice = resolveFallbackPresetVoice(request)
                limiter.acquire()
                executePreset(
                    endpointUrl = endpoint.chatCompletionsUrl,
                    apiKey = engine.apiKey,
                    model = resolvePresetModel(engine.model),
                    voiceId = fallbackVoice,
                    request = request,
                    streamPcm = false,
                    attemptTimeoutMs = minOf(options.attemptTimeoutMs, FALLBACK_PRESET_TIMEOUT_MS),
                    maxRetries = 0,
                )
            }
        }

        val presetVoice = resolvePresetVoiceId(request)
        val useStreamPcm = options.resolvedTransportMode == MimoTransportMode.HYBRID_FIRST_STREAM_PCM &&
            request.preferStreamingPcm
        limiter.acquire()
        return executePreset(
            endpointUrl = endpoint.chatCompletionsUrl,
            apiKey = engine.apiKey,
            model = resolvePresetModel(engine.model),
            voiceId = presetVoice,
            request = request,
            streamPcm = useStreamPcm,
            attemptTimeoutMs = options.attemptTimeoutMs,
            maxRetries = options.maxRetries,
        )
    }

    private suspend fun executeVoiceClone(
        endpointUrl: String,
        apiKey: String,
        request: CloudTtsSynthesisRequest,
        referenceDataUrl: String,
        options: MimoTtsOptions,
    ): CloudTtsAudio {
        // Phase 0 实锤：voiceclone 的 stream:true 是假流式，必须一律走 stream:false + mp3
        val payload = buildChatCompletionsPayload(
            model = MimoProtocolHelper.MODEL_TTS_VOICE_CLONE,
            audioVoice = referenceDataUrl,
            audioFormat = "mp3",
            stream = false,
            request = request,
        )
        val httpRequest = buildPostRequest(endpointUrl, apiKey, payload, acceptSse = false)
        val bytes = MimoCallRunner.executeWithRetry(
            client = httpClientProvider(),
            request = httpRequest,
            attemptTimeoutMs = options.attemptTimeoutMs,
            maxRetries = options.maxRetries,
        ) { response ->
            val bodyStr = response.body.string()
            MimoProtocolHelper.extractNonStreamingAudioBytes(bodyStr)
                ?: throw MimoRequestException(
                    kind = MimoFailureKind.EMPTY_AUDIO,
                    message = "MiMo voiceclone 未返回音频数据",
                )
        }
        return CloudTtsAudio(bytes, "mp3", MimoProtocolHelper.DEFAULT_SAMPLE_RATE)
    }

    private suspend fun executePreset(
        endpointUrl: String,
        apiKey: String,
        model: String,
        voiceId: String,
        request: CloudTtsSynthesisRequest,
        streamPcm: Boolean,
        attemptTimeoutMs: Long,
        maxRetries: Int,
    ): CloudTtsAudio {
        val payload = buildChatCompletionsPayload(
            model = model,
            audioVoice = voiceId,
            audioFormat = if (streamPcm) "pcm16" else "mp3",
            stream = streamPcm,
            request = request,
        )
        val httpRequest = buildPostRequest(endpointUrl, apiKey, payload, acceptSse = streamPcm)
        val coroutineContext = currentCoroutineContext()
        return if (streamPcm) {
            val pcm = MimoCallRunner.executeWithRetry(
                client = httpClientProvider(),
                request = httpRequest,
                attemptTimeoutMs = attemptTimeoutMs,
                maxRetries = maxRetries,
            ) { response ->
                val rawPcm = response.body.source().use { source ->
                    MimoProtocolHelper.decodeSsePcm16Stream(
                        source = source,
                        isCancelled = { !coroutineContext.isActive },
                    )
                }
                if (rawPcm.isEmpty()) {
                    throw MimoRequestException(
                        kind = MimoFailureKind.EMPTY_AUDIO,
                        message = "MiMo 流式 PCM 未返回音频数据",
                    )
                }
                rawPcm
            }
            CloudTtsAudio(
                bytes = MimoProtocolHelper.pcm16MonoToWav(pcm, MimoProtocolHelper.DEFAULT_SAMPLE_RATE),
                format = "wav",
                sampleRate = MimoProtocolHelper.DEFAULT_SAMPLE_RATE,
            )
        } else {
            val mp3 = MimoCallRunner.executeWithRetry(
                client = httpClientProvider(),
                request = httpRequest,
                attemptTimeoutMs = attemptTimeoutMs,
                maxRetries = maxRetries,
            ) { response ->
                val bodyStr = response.body.string()
                MimoProtocolHelper.extractNonStreamingAudioBytes(bodyStr)
                    ?: throw MimoRequestException(
                        kind = MimoFailureKind.EMPTY_AUDIO,
                        message = "MiMo TTS 未返回音频数据",
                    )
            }
            CloudTtsAudio(mp3, "mp3", MimoProtocolHelper.DEFAULT_SAMPLE_RATE)
        }
    }

    internal fun buildChatCompletionsPayload(
        model: String,
        audioVoice: String,
        audioFormat: String,
        stream: Boolean,
        request: CloudTtsSynthesisRequest,
    ): String {
        val cleanDirector = request.directorInstruction
            ?.let(MimoProtocolHelper::stripSpeedWords)
            ?.takeIf(String::isNotBlank)
        val userInstruction = cleanDirector
            ?: MimoProtocolHelper.stripSpeedWords(request.instructions).takeIf(String::isNotBlank)

        val assistantContent = MimoProtocolHelper.formatAssistantText(
            text = request.text,
            style = if (cleanDirector != null) "" else request.style,
            audioTags = request.audioTags,
            allowTags = true,
        )

        val messages = JsonArray().apply {
            if (!userInstruction.isNullOrBlank()) {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    addProperty("content", userInstruction)
                })
            }
            add(JsonObject().apply {
                addProperty("role", "assistant")
                addProperty("content", assistantContent)
            })
        }

        val audio = JsonObject().apply {
            addProperty("format", audioFormat)
            if (audioVoice.isNotBlank()) {
                addProperty("voice", audioVoice)
            }
        }

        return JsonObject().apply {
            addProperty("model", model)
            add("messages", messages)
            add("audio", audio)
            addProperty("stream", stream)
        }.toString()
    }

    private fun buildPostRequest(
        endpointUrl: String,
        apiKey: String,
        payload: String,
        acceptSse: Boolean,
    ): Request = Request.Builder()
        .url(endpointUrl)
        .header(
            MimoProtocolHelper.HEADER_AUTHORIZATION,
            MimoProtocolHelper.bearerAuthHeaderValue(apiKey),
        )
        .header("Content-Type", "application/json")
        .apply {
            if (acceptSse) header("Accept", "text/event-stream")
        }
        .post(payload.toRequestBody(JSON_MEDIA_TYPE))
        .build()

    /**
     * 解析是否执行 `voiceclone` 并读取参考音频编码为 Data URL。
     * 返回 null 表示自动平滑降级到预置音色（如蜂窝网禁克隆、样本文件缺失或损坏）。
     */
    internal fun resolveVoiceCloneReference(
        request: CloudTtsSynthesisRequest,
        options: MimoTtsOptions,
    ): String? {
        val wantsClone = request.mimoMode.equals(CloudTtsVoiceConfig.MIMO_MODE_VOICE_CLONE, ignoreCase = true) ||
            request.voiceId.startsWith(CLONE_VOICE_PREFIX) ||
            !request.referenceAudioPath.isNullOrBlank()
        if (!wantsClone) return null

        if (!options.allowCellularVoiceClone && isCellularNetwork()) {
            return null
        }

        val path = request.referenceAudioPath?.trim().orEmpty()
        if (path.isEmpty()) return null
        val file = File(path)
        if (!file.isFile || !file.canRead()) return null
        val size = file.length()
        if (size <= 0L || size > MAX_REFERENCE_FILE_BYTES) return null

        val rawBytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        if (rawBytes.isEmpty()) return null

        val isWav = rawBytes.size >= 12 &&
            rawBytes[0] == 'R'.code.toByte() &&
            rawBytes[1] == 'I'.code.toByte() &&
            rawBytes[2] == 'F'.code.toByte() &&
            rawBytes[3] == 'F'.code.toByte()

        val preparedBytes = if (isWav) {
            rawBytes
        } else {
            MimoProtocolHelper.trimMp3ToMaxDuration(rawBytes, MimoProtocolHelper.MAX_REFERENCE_AUDIO_MS)
        }
        val mime = if (isWav) "audio/wav" else "audio/mpeg"
        return "data:$mime;base64,${MimoProtocolHelper.encodeBase64(preparedBytes)}"
    }

    private fun resolvePresetModel(configuredModel: String): String {
        val trimmed = configuredModel.trim()
        return when {
            trimmed.isEmpty() -> MimoProtocolHelper.MODEL_TTS_PRESET
            trimmed.equals(MimoProtocolHelper.MODEL_TTS_VOICE_CLONE, ignoreCase = true) ->
                MimoProtocolHelper.MODEL_TTS_PRESET
            trimmed.equals(MimoProtocolHelper.MODEL_TTS_VOICE_DESIGN, ignoreCase = true) ->
                MimoProtocolHelper.MODEL_TTS_PRESET
            else -> trimmed
        }
    }

    private fun resolvePresetVoiceId(request: CloudTtsSynthesisRequest): String {
        val voice = request.voiceId.trim()
        if (voice.isNotEmpty() && !voice.startsWith(CLONE_VOICE_PREFIX)) {
            return voice
        }
        return resolveFallbackPresetVoice(request)
    }

    private fun resolveFallbackPresetVoice(request: CloudTtsSynthesisRequest): String {
        val fallback = request.fallbackPresetVoice?.trim().orEmpty()
        return if (fallback.isNotEmpty() && !fallback.startsWith(CLONE_VOICE_PREFIX)) {
            fallback
        } else {
            MimoProtocolHelper.DEFAULT_VOICE_ID
        }
    }

    companion object {
        private const val CLONE_VOICE_PREFIX = "clone:"
        private const val MAX_REFERENCE_FILE_BYTES = 6 * 1024 * 1024L
        private const val FALLBACK_PRESET_TIMEOUT_MS = 6_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultIsCellularNetwork(): Boolean = runCatching {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            val hasCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            val hasUnmetered = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            hasCellular && !hasUnmetered
        }.getOrDefault(false)
    }
}
