package io.legado.app.help.readaloud.playback

import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.model.readaloud.CharacterPerformanceProfile
import io.legado.app.domain.model.readaloud.CloudTtsAudio
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceCatalogType
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.profile
import io.legado.app.help.readaloud.mimo.ErrorSanitizer
import io.legado.app.help.readaloud.mimo.MimoFailureKind
import io.legado.app.help.readaloud.mimo.MimoProtocolHelper
import io.legado.app.help.readaloud.mimo.MimoRequestException
import io.legado.app.help.readaloud.mimo.MimoResilienceHub
import io.legado.app.help.readaloud.mimo.MimoTtsOptions
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class CloudTtsAudioSynthesizer internal constructor(
    private val engineGateway: CloudTtsEngineGateway,
    private val registry: CloudTtsProviderRegistry,
) {
    constructor(engineGateway: CloudTtsEngineGateway) : this(
        engineGateway = engineGateway,
        registry = CloudTtsProviderRegistry(),
    )

    suspend fun getEngine(engineId: String): CloudTtsEngine? = withContext(Dispatchers.IO) {
        engineGateway.get(engineId)
    }

    suspend fun isMimoFallbackToSystemEnabled(engineId: String): Boolean = withContext(Dispatchers.IO) {
        val engine = engineGateway.get(engineId) ?: return@withContext false
        if (engine.provider != CloudTtsProviderType.Mimo) return@withContext false
        MimoTtsOptions.parse(engine.optionsJson).fallbackToSystemTts
    }

    suspend fun fetchVoices(engineId: String): List<CloudTtsVoiceDescriptor> =
        withContext(Dispatchers.IO) {
            val engine = engineGateway.get(engineId) ?: error("云 TTS 引擎不存在")
            require(engine.enabled) { "云 TTS 引擎已停用" }
            registry.get(engine.provider).fetchVoices(engine)
        }

    suspend fun fetchVoices(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor> =
        withContext(Dispatchers.IO) {
            registry.get(engine.provider).fetchVoices(engine)
        }

    suspend fun synthesize(
        engine: CloudTtsEngine,
        request: CloudTtsSynthesisRequest,
        output: File,
    ): Boolean = withContext(Dispatchers.IO) {
        val audio = synthesizeWithProvider(engine, request)
        output.parentFile?.mkdirs()
        output.writeBytes(audio.bytes)
        output.length() > 0
    }

    suspend fun synthesize(
        voice: ReadAloudVoice,
        text: String,
        output: File,
        styleOverride: String = "",
        characterPerformance: CharacterPerformanceProfile? = null,
        roleType: SpeechRoleType = SpeechRoleType.Unknown,
        directorInstruction: String? = null,
        audioTags: List<String> = emptyList(),
        preferStreamingPcm: Boolean = false,
    ): Boolean = withContext(Dispatchers.IO) {
        val engine = engineGateway.get(voice.engineId) ?: return@withContext false
        if (!engine.enabled) return@withContext false
        val config = runCatching {
            GSON.fromJson(voice.traitsJson, CloudTtsVoiceConfig::class.java)
        }.getOrNull() ?: CloudTtsVoiceConfig()
        val emotionControl = if (config.automaticEmotion != false) {
            CloudTtsEmotionMapper.map(engine.provider, styleOverride)
        } else {
            CloudTtsEmotionControl()
        }
        val mappedStyle = resolveMappedStyle(engine, voice, emotionControl)
        val cleanDirectorInstruction = directorInstruction
            ?.let(MimoProtocolHelper::stripSpeedWords)
            ?.takeIf(String::isNotBlank)
        val hasDirector = cleanDirectorInstruction != null

        // 当存在中文导演指令时，不再拼接英文内部独白套话或静态人物套话，避免中英混杂干扰表演
        val characterInstruction = if (!hasDirector && config.characterPersonality != false) {
            CharacterPerformanceInstructionBuilder.build(engine.provider, characterPerformance)
        } else ""
        val roleInstruction = if (!hasDirector && config.thoughtPerformance != false) {
            CloudTtsRoleInstructionMapper.map(engine.provider, roleType)
        } else ""
        val instructions = if (hasDirector) {
            cleanDirectorInstruction
        } else {
            listOfNotNull(
                config.instructions.takeIf(String::isNotBlank),
                characterInstruction.takeIf(String::isNotBlank),
                roleInstruction.takeIf(String::isNotBlank),
                emotionControl.instruction.takeIf(String::isNotBlank),
            ).joinToString(" ")
        }
        val audio = synthesizeWithProvider(
            engine = engine,
            request = CloudTtsSynthesisRequest(
                text = text,
                voiceId = voice.speakerId,
                locale = config.locale,
                style = mappedStyle ?: config.style,
                role = config.role,
                instructions = instructions,
                speed = config.speed,
                pitch = config.pitch,
                volume = config.volume,
                format = config.format,
                sampleRate = config.sampleRate,
                directorInstruction = cleanDirectorInstruction,
                audioTags = MimoProtocolHelper.sanitizeAudioTags(audioTags),
                mimoMode = config.mimoMode,
                referenceAudioPath = config.referenceAudioPath,
                fallbackPresetVoice = config.fallbackPresetVoice,
                preferStreamingPcm = preferStreamingPcm,
            ),
        )
        output.parentFile?.mkdirs()
        output.writeBytes(audio.bytes)
        output.length() > 0
    }

    private fun resolveMappedStyle(
        engine: CloudTtsEngine,
        voice: ReadAloudVoice,
        emotionControl: CloudTtsEmotionControl,
    ): String? {
        if (emotionControl.style.isBlank()) return null
        if (voice.emotionCatalogJson.isBlank()) {
            // Bug #2 修复：SpeechVoiceRouter 默认回落音色不硬填 "[]"；当目录未指定时，
            // 对内置目录引擎按官方支持样式匹配，否则直接放行已映射样式，不再静默丢失情绪。
            if (engine.provider.profile.voiceCatalogType == CloudTtsVoiceCatalogType.BuiltIn) {
                val builtInStyles = runCatching {
                    val catalog = registry.get(engine.provider).fetchVoices(engine)
                    val matched = catalog.firstOrNull { it.id == voice.speakerId }
                        ?: catalog.firstOrNull()
                    matched?.styles?.toSet().orEmpty()
                }.getOrDefault(emptySet())
                if (builtInStyles.isNotEmpty()) {
                    return emotionControl.style.takeIf { it in builtInStyles }
                }
            }
            return emotionControl.style
        }
        val supportedStyles = runCatching {
            GSON.fromJson(voice.emotionCatalogJson, Array<String>::class.java)?.toSet().orEmpty()
        }.getOrDefault(emptySet())
        return emotionControl.style.takeIf { it in supportedStyles }
    }

    private suspend fun synthesizeWithProvider(
        engine: CloudTtsEngine,
        request: CloudTtsSynthesisRequest,
    ): CloudTtsAudio {
        val provider = registry.get(engine.provider)
        if (engine.provider != CloudTtsProviderType.Mimo) {
            return try {
                provider.synthesizeSuspend(engine, request)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                throw IOException(ErrorSanitizer.sanitize(t.message ?: t.javaClass.simpleName), t)
            }
        }

        val breaker = MimoResilienceHub.breakerFor(engine.id)
        if (!breaker.allowRequest()) {
            val remainSec = (breaker.remainingCooldownMs() + 999L) / 1_000L
            throw MimoRequestException(
                kind = MimoFailureKind.CIRCUIT_OPEN,
                message = "MiMo 弱网熔断冷却中（剩余 ${remainSec}s）",
            )
        }
        return try {
            provider.synthesizeSuspend(engine, request).also {
                breaker.recordSuccess()
            }
        } catch (e: CancellationException) {
            breaker.cancelProbe()
            throw e
        } catch (e: MimoRequestException) {
            breaker.recordFailure(countsForBreaker = e.tripsWeakNetworkBreaker)
            throw e
        } catch (t: Throwable) {
            breaker.recordFailure(countsForBreaker = true)
            throw MimoRequestException(
                kind = MimoFailureKind.NETWORK,
                message = ErrorSanitizer.sanitize(t.message ?: t.javaClass.simpleName),
                cause = t,
            )
        }
    }
}
