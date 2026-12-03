package io.legado.app.help.readaloud.director

import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.MimoDirectorGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.mimo.CharacterVoiceDesignRecord
import io.legado.app.domain.model.readaloud.mimo.VoiceDesignCandidate
import io.legado.app.domain.model.readaloud.mimo.VoiceDesignStatus
import io.legado.app.help.readaloud.mimo.ErrorSanitizer
import io.legado.app.help.readaloud.mimo.MimoProtocolHelper
import io.legado.app.help.readaloud.mimo.MimoTtsOptions
import io.legado.app.help.readaloud.mimo.MimoVoiceDesignClient
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * 负责 MiMo 角色音色生命周期（`voicedesign` 抽卡 -> 候选管理 -> 锁盘 `voiceclone` -> 管线 A 绑定 / 回退预置 / 龙套晋升）。
 *
 * 锁定音色后自动注册为 `ReadAloudVoice(engineType = ENGINE_CLOUD, managedBy = "mimo_clone", speakerId = "clone:<uuid>")`
 * 并写入 `BookVoiceBinding(subjectType = SUBJECT_CHARACTER, locked = true)`，零数据库迁移无缝接通管线 A。
 */
class MimoRoleVoiceDesignUseCase(
    private val directorGateway: MimoDirectorGateway,
    private val cloudTtsEngineGateway: CloudTtsEngineGateway,
    private val voiceGateway: ReadAloudVoiceGateway,
    private val bookKnowledgeGateway: BookKnowledgeGateway,
    private val voiceDesignClient: MimoVoiceDesignClient,
) {

    private val roleLocks = ConcurrentHashMap<Pair<String, String>, Mutex>()

    suspend fun generateCandidates(
        bookUrl: String,
        characterKey: String,
        promptOverride: String? = null,
        count: Int = DEFAULT_CANDIDATE_COUNT,
        auditionText: String = MimoProtocolHelper.DEFAULT_AUDITION_TEXT,
        engineId: String? = null,
    ): Result<CharacterVoiceDesignRecord> = roleMutex(bookUrl, characterKey).withLock {
        runCatching {
            val existing = directorGateway.getCharacter(bookUrl, characterKey)
                ?: error("未找到角色档案：$characterKey")
            val engine = resolveMimoEngine(engineId)
                ?: error("未找到已配置的 MiMo 云 TTS 引擎或 API Key 为空")
            val effectivePrompt = MimoProtocolHelper.stripSpeedWords(
                promptOverride?.takeIf { it.isNotBlank() }
                    ?: existing.voiceDesignPrompt.ifBlank { buildFallbackVoicePrompt(existing) },
            ).ifBlank { buildFallbackVoicePrompt(existing) }

            val previousStatus = existing.status
            val now = System.currentTimeMillis()
            directorGateway.upsertCharacter(
                existing.copy(
                    voiceDesignPrompt = effectivePrompt,
                    status = VoiceDesignStatus.DESIGNING,
                    updatedAtMs = now,
                ),
            )

            try {
                val targetCount = count.coerceIn(1, MAX_CANDIDATES_PER_ROLL)
                val generated = mutableListOf<VoiceDesignCandidate>()
                var lastError: Throwable? = null
                for (attempt in 1..targetCount) {
                    try {
                        val sample = voiceDesignClient.designVoiceSample(
                            engine = engine,
                            voicePrompt = effectivePrompt,
                            auditionText = auditionText,
                        )
                        val candidateId = UUID.randomUUID().toString().replace("-", "").take(12)
                        val saved = voiceDesignClient.saveCandidateMp3(
                            bookUrl = bookUrl,
                            characterKey = characterKey,
                            candidateId = candidateId,
                            mp3Bytes = sample.mp3Bytes,
                        )
                        generated += VoiceDesignCandidate(
                            id = candidateId,
                            filePath = saved.filePath,
                            durationMs = saved.durationMs,
                            fileBytes = saved.fileBytes,
                            createdAtMs = System.currentTimeMillis(),
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        lastError = error
                    }
                }

                if (generated.isEmpty()) {
                    directorGateway.upsertCharacter(
                        existing.copy(
                            voiceDesignPrompt = effectivePrompt,
                            status = previousStatus,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    throw IllegalStateException(
                        ErrorSanitizer.sanitize(lastError?.message).ifBlank { "MiMo 音色抽卡失败" },
                        lastError,
                    )
                }

                val retainedExisting = existing.candidates.filter { File(it.filePath).isFile }
                val mergedCandidates = (generated + retainedExisting)
                    .distinctBy { it.id }
                    .take(MAX_RETAINED_CANDIDATES)
                val nextStatus = if (
                    previousStatus == VoiceDesignStatus.LOCKED && !existing.lockedVoiceId.isNullOrBlank()
                ) {
                    VoiceDesignStatus.LOCKED
                } else {
                    VoiceDesignStatus.CANDIDATES_READY
                }
                val updated = existing.copy(
                    voiceDesignPrompt = effectivePrompt,
                    status = nextStatus,
                    candidates = mergedCandidates,
                    updatedAtMs = System.currentTimeMillis(),
                )
                directorGateway.upsertCharacter(updated)
                updated
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    directorGateway.upsertCharacter(
                        existing.copy(status = previousStatus, updatedAtMs = System.currentTimeMillis()),
                    )
                }
                throw cancelled
            }
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun lockCandidate(
        bookUrl: String,
        characterKey: String,
        candidateId: String,
        userLocked: Boolean = true,
        engineId: String? = null,
    ): Result<CharacterVoiceDesignRecord> = roleMutex(bookUrl, characterKey).withLock {
        runCatching {
            val existing = directorGateway.getCharacter(bookUrl, characterKey)
                ?: error("未找到角色档案：$characterKey")
            val candidate = existing.candidates.firstOrNull { it.id == candidateId }
                ?: error("未找到候选音色：$candidateId")
            val engine = resolveMimoEngine(engineId)
                ?: error("未找到已配置的 MiMo 云 TTS 引擎")

            val saved = voiceDesignClient.promoteToLockedSample(
                bookUrl = bookUrl,
                characterKey = characterKey,
                sourceFile = File(candidate.filePath),
            )
            val profileId = ensureCharacterProfileId(existing)
            val now = System.currentTimeMillis()
            val existingVoice = existing.lockedVoiceId?.let { voiceGateway.getVoice(it) }
                ?.takeIf {
                    it.engineType == ReadAloudVoice.ENGINE_CLOUD &&
                        it.engineId == engine.id &&
                        it.managedBy == MANAGED_BY_MIMO_CLONE &&
                        it.speakerId.startsWith(CLONE_SPEAKER_PREFIX)
                }
            val speakerId = existingVoice?.speakerId ?: "$CLONE_SPEAKER_PREFIX${UUID.randomUUID()}"
            val voiceId = existingVoice?.id ?: SpeechIdentity.voiceId(
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = engine.id,
                speakerId = speakerId,
            )
            val cleanPrompt = MimoProtocolHelper.stripSpeedWords(existing.voiceDesignPrompt)
            val fallbackPreset = MimoProtocolHelper.pickFallbackPresetVoice(existing.gender, existing.age)
            val voiceConfig = CloudTtsVoiceConfig(
                locale = "zh-CN",
                format = "mp3",
                sampleRate = MimoProtocolHelper.DEFAULT_SAMPLE_RATE,
                mimoMode = CloudTtsVoiceConfig.MIMO_MODE_VOICE_CLONE,
                referenceAudioPath = saved.filePath,
                referenceAudioSha256 = saved.sha256,
                voiceDesignPrompt = cleanPrompt,
                fallbackPresetVoice = fallbackPreset,
            )
            val voice = ReadAloudVoice(
                id = voiceId,
                engineType = ReadAloudVoice.ENGINE_CLOUD,
                engineId = engine.id,
                speakerId = speakerId,
                displayName = "${existing.characterName} (MiMo)",
                traitsJson = GSON.toJson(voiceConfig),
                emotionCatalogJson = GSON.toJson(MimoProtocolHelper.EMOTION_STYLES),
                managedBy = MANAGED_BY_MIMO_CLONE,
                enabled = true,
                available = true,
                excluded = false,
                revision = (existingVoice?.revision ?: 0L) + 1L,
                createdAt = existingVoice?.createdAt ?: now,
                updatedAt = now,
            )
            voiceGateway.upsertVoice(voice)

            val existingBinding = voiceGateway.getBinding(
                bookUrl = bookUrl,
                subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                subjectId = profileId,
            )
            voiceGateway.upsertBinding(
                BookVoiceBinding(
                    bookUrl = bookUrl,
                    subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                    subjectId = profileId,
                    voiceId = voice.id,
                    locked = true,
                    source = if (userLocked) BookVoiceBinding.SOURCE_USER else BookVoiceBinding.SOURCE_AUTO,
                    confidence = 1f,
                    createdAt = existingBinding?.createdAt ?: now,
                    updatedAt = now,
                ),
            )

            val updated = existing.copy(
                isExtra = false,
                voiceDesignPrompt = cleanPrompt,
                status = VoiceDesignStatus.LOCKED,
                lockedSamplePath = saved.filePath,
                lockedSampleSha256 = saved.sha256,
                lockedVoiceId = voice.id,
                userLocked = userLocked,
                profileId = profileId,
                updatedAtMs = now,
            )
            directorGateway.upsertCharacter(updated)
            updated
        }.onFailure { if (it is CancellationException) throw it }
    }

    /**
     * 后台自动为核心角色抽卡 1–2 次择优锁盘，不阻塞朗读。
     * 仅对 `!isExtra && dialogueCount >= 3` 且单书已锁定自定义音色 < 18 的未锁定角色执行。
     */
    suspend fun ensureAutoLockedIfEligible(
        bookUrl: String,
        characterKey: String,
        engineId: String? = null,
    ): Result<CharacterVoiceDesignRecord?> = runCatching {
        val engine = resolveMimoEngine(engineId) ?: return@runCatching null
        val options = MimoTtsOptions.parse(engine.optionsJson)
        if (!options.autoVoiceDesignEnabled) return@runCatching null

        val allCharacters = directorGateway.getBookCharacters(bookUrl)
        val record = allCharacters.firstOrNull { it.characterKey == characterKey }
            ?: return@runCatching null
        if (record.userLocked || record.status == VoiceDesignStatus.DESIGNING) {
            return@runCatching record
        }
        if (record.status == VoiceDesignStatus.LOCKED &&
            !record.lockedSamplePath.isNullOrBlank() &&
            File(record.lockedSamplePath).isFile
        ) {
            return@runCatching record
        }
        val lockedCustomCount = countLockedCustomVoices(allCharacters)
        if (!isEligibleForAutoVoiceDesign(record, lockedCustomCount)) {
            if (!record.isExtra &&
                record.dialogueCount >= MIN_DIALOGUE_COUNT_FOR_AUTO_DESIGN &&
                lockedCustomCount >= MAX_CUSTOM_VOICES_PER_BOOK &&
                record.status == VoiceDesignStatus.UNASSIGNED
            ) {
                resetToPreset(bookUrl, characterKey, engineId = engine.id)
            }
            return@runCatching null
        }

        val generated = generateCandidates(
            bookUrl = bookUrl,
            characterKey = characterKey,
            count = AUTO_DESIGN_ATTEMPTS,
            engineId = engine.id,
        ).getOrThrow()

        val bestCandidate = pickBestCandidate(generated.candidates) ?: return@runCatching generated
        lockCandidate(
            bookUrl = bookUrl,
            characterKey = characterKey,
            candidateId = bestCandidate.id,
            userLocked = false,
            engineId = engine.id,
        ).getOrThrow()
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun updateVoicePrompt(
        bookUrl: String,
        characterKey: String,
        voiceDesignPrompt: String,
    ): Result<CharacterVoiceDesignRecord> = roleMutex(bookUrl, characterKey).withLock {
        runCatching {
            val existing = directorGateway.getCharacter(bookUrl, characterKey)
                ?: error("未找到角色档案：$characterKey")
            val cleaned = MimoProtocolHelper.stripSpeedWords(voiceDesignPrompt).take(MAX_PROMPT_CHARS)
            val updated = existing.copy(
                voiceDesignPrompt = cleaned,
                updatedAtMs = System.currentTimeMillis(),
            )
            directorGateway.upsertCharacter(updated)
            updated
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun resetToPreset(
        bookUrl: String,
        characterKey: String,
        presetVoiceSpeakerId: String? = null,
        engineId: String? = null,
    ): Result<CharacterVoiceDesignRecord> = roleMutex(bookUrl, characterKey).withLock {
        runCatching {
            val existing = directorGateway.getCharacter(bookUrl, characterKey)
                ?: error("未找到角色档案：$characterKey")
            val now = System.currentTimeMillis()

            existing.lockedVoiceId?.let { oldVoiceId ->
                voiceGateway.getVoice(oldVoiceId)
                    ?.takeIf { it.managedBy == MANAGED_BY_MIMO_CLONE }
                    ?.let { voiceGateway.deleteVoice(it) }
            }
            existing.lockedSamplePath?.let { path ->
                runCatching { File(path).delete() }
            }

            val engine = resolveMimoEngine(engineId)
            val presetSpeaker = presetVoiceSpeakerId?.takeIf { it.isNotBlank() }
                ?: MimoProtocolHelper.pickFallbackPresetVoice(existing.gender, existing.age)
            val presetVoice = engine?.let { ensurePresetVoice(it, presetSpeaker, now) }

            val profileId = existing.profileId ?: findExistingProfileId(existing)
            if (!profileId.isNullOrBlank()) {
                val oldBinding = voiceGateway.getBinding(
                    bookUrl = bookUrl,
                    subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                    subjectId = profileId,
                )
                if (presetVoice != null) {
                    voiceGateway.upsertBinding(
                        BookVoiceBinding(
                            bookUrl = bookUrl,
                            subjectType = BookVoiceBinding.SUBJECT_CHARACTER,
                            subjectId = profileId,
                            voiceId = presetVoice.id,
                            locked = false,
                            source = BookVoiceBinding.SOURCE_AUTO,
                            confidence = 0.85f,
                            createdAt = oldBinding?.createdAt ?: now,
                            updatedAt = now,
                        ),
                    )
                } else if (oldBinding != null) {
                    voiceGateway.deleteBinding(oldBinding)
                }
            }

            val updated = existing.copy(
                status = VoiceDesignStatus.FALLBACK_PRESET,
                lockedSamplePath = null,
                lockedSampleSha256 = null,
                lockedVoiceId = presetVoice?.id,
                userLocked = false,
                updatedAtMs = now,
            )
            directorGateway.upsertCharacter(updated)
            updated
        }.onFailure { if (it is CancellationException) throw it }
    }

    suspend fun promoteExtraToCustomVoice(
        bookUrl: String,
        characterKey: String,
    ): Result<CharacterVoiceDesignRecord> = roleMutex(bookUrl, characterKey).withLock {
        runCatching {
            val existing = directorGateway.getCharacter(bookUrl, characterKey)
                ?: error("未找到角色档案：$characterKey")
            val profileId = ensureCharacterProfileId(existing)
            val nextStatus = if (existing.status == VoiceDesignStatus.FALLBACK_PRESET) {
                VoiceDesignStatus.UNASSIGNED
            } else {
                existing.status
            }
            val updated = existing.copy(
                isExtra = false,
                status = nextStatus,
                profileId = profileId,
                updatedAtMs = System.currentTimeMillis(),
            )
            directorGateway.upsertCharacter(updated)
            updated
        }.onFailure { if (it is CancellationException) throw it }
    }

    private suspend fun ensurePresetVoice(
        engine: CloudTtsEngine,
        speakerId: String,
        now: Long,
    ): ReadAloudVoice {
        val voiceId = SpeechIdentity.voiceId(
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = engine.id,
            speakerId = speakerId,
        )
        voiceGateway.getVoice(voiceId)?.let { existing ->
            if (existing.enabled && existing.available) return existing
            val revived = existing.copy(enabled = true, available = true, updatedAt = now)
            voiceGateway.upsertVoice(revived)
            return revived
        }
        val preset = MimoProtocolHelper.OFFICIAL_PRESET_VOICES.firstOrNull { it.id == speakerId }
        val config = CloudTtsVoiceConfig(
            locale = preset?.locale.orEmpty().ifBlank { "zh-CN" },
            format = "mp3",
            sampleRate = MimoProtocolHelper.DEFAULT_SAMPLE_RATE,
            mimoMode = CloudTtsVoiceConfig.MIMO_MODE_PRESET,
            fallbackPresetVoice = speakerId,
        )
        val voice = ReadAloudVoice(
            id = voiceId,
            engineType = ReadAloudVoice.ENGINE_CLOUD,
            engineId = engine.id,
            speakerId = speakerId,
            displayName = preset?.displayName ?: speakerId,
            traitsJson = GSON.toJson(config),
            emotionCatalogJson = GSON.toJson(MimoProtocolHelper.EMOTION_STYLES),
            managedBy = ReadAloudVoice.MANAGED_BY_CONFIGURED_TTS,
            enabled = true,
            available = true,
            excluded = false,
            revision = 1L,
            createdAt = now,
            updatedAt = now,
        )
        voiceGateway.upsertVoice(voice)
        return voice
    }

    private suspend fun findExistingProfileId(record: CharacterVoiceDesignRecord): String? {
        val profiles = bookKnowledgeGateway.getCharacterProfiles(record.bookUrl, 500)
        return profiles.firstOrNull {
            (!record.profileId.isNullOrBlank() && it.id == record.profileId) ||
                it.name == record.characterName
        }?.id
    }

    private suspend fun ensureCharacterProfileId(record: CharacterVoiceDesignRecord): String {
        val existingId = findExistingProfileId(record)
        if (!existingId.isNullOrBlank()) return existingId
        val now = System.currentTimeMillis()
        val id = "mimo-char:${MimoProtocolHelper.sha256Hex("${record.bookUrl}\u0000${record.characterKey}").take(24)}"
        val profile = BookCharacterProfile(
            id = id,
            bookUrl = record.bookUrl,
            name = record.characterName,
            aliasesJson = GSON.toJson(record.aliases.take(MAX_PROFILE_ALIASES)),
            voiceGender = normalizeProfileGender(record.gender),
            voiceAgeBand = normalizeProfileAgeBand(record.age),
            personality = record.voiceDesignPrompt.take(120),
            status = BookCharacterProfile.STATUS_ACTIVE,
            source = BookCharacterProfile.SOURCE_AI,
            confidence = 0.9f,
            createdAt = now,
            updatedAt = now,
        )
        bookKnowledgeGateway.upsertCharacterProfile(profile)
        return id
    }

    private suspend fun resolveMimoEngine(engineId: String?): CloudTtsEngine? {
        if (!engineId.isNullOrBlank()) {
            val specific = cloudTtsEngineGateway.get(engineId)
            if (specific != null && specific.provider == CloudTtsProviderType.Mimo && specific.apiKey.isNotBlank()) {
                return specific
            }
        }
        val mimoEngines = cloudTtsEngineGateway.getAll()
            .filter { it.provider == CloudTtsProviderType.Mimo && it.apiKey.isNotBlank() }
        return mimoEngines.firstOrNull { it.enabled } ?: mimoEngines.firstOrNull()
    }

    private fun roleMutex(bookUrl: String, characterKey: String): Mutex =
        roleLocks.computeIfAbsent(bookUrl to characterKey) { Mutex() }

    companion object {
        const val MANAGED_BY_MIMO_CLONE = "mimo_clone"
        const val CLONE_SPEAKER_PREFIX = "clone:"
        const val MAX_CUSTOM_VOICES_PER_BOOK = 18
        const val MIN_DIALOGUE_COUNT_FOR_AUTO_DESIGN = 3
        const val DEFAULT_CANDIDATE_COUNT = 3
        const val AUTO_DESIGN_ATTEMPTS = 2
        private const val MAX_CANDIDATES_PER_ROLL = 5
        private const val MAX_RETAINED_CANDIDATES = 6
        private const val MAX_PROMPT_CHARS = 200
        private const val MAX_PROFILE_ALIASES = 6
        private const val IDEAL_CANDIDATE_DURATION_MS = 4_500L

        internal fun countLockedCustomVoices(characters: List<CharacterVoiceDesignRecord>): Int =
            characters.count {
                it.status == VoiceDesignStatus.LOCKED && !it.lockedSamplePath.isNullOrBlank()
            }

        /**
         * 龙套防爆炸与核心角色门槛判定：
         * - 龙套不造音色；
         * - 累计对白 < 3 句不自动造音色；
         * - 用户已锁定 / 正在抽卡 / 单书自定义音色数 >= 18 不自动造音色。
         */
        internal fun isEligibleForAutoVoiceDesign(
            record: CharacterVoiceDesignRecord,
            currentLockedCustomCount: Int,
        ): Boolean {
            if (record.isExtra) return false
            if (record.userLocked) return false
            if (record.status == VoiceDesignStatus.LOCKED || record.status == VoiceDesignStatus.DESIGNING) {
                return false
            }
            if (record.dialogueCount < MIN_DIALOGUE_COUNT_FOR_AUTO_DESIGN) return false
            if (currentLockedCustomCount >= MAX_CUSTOM_VOICES_PER_BOOK) return false
            return true
        }

        internal fun pickBestCandidate(candidates: List<VoiceDesignCandidate>): VoiceDesignCandidate? {
            if (candidates.isEmpty()) return null
            val valid = candidates.filter { it.fileBytes > 0L && it.durationMs in 1_200L..9_500L }
            val pool = valid.ifEmpty { candidates.filter { it.fileBytes > 0L } }.ifEmpty { candidates }
            return pool.minByOrNull { abs(it.durationMs - IDEAL_CANDIDATE_DURATION_MS) }
        }

        internal fun buildFallbackVoicePrompt(record: CharacterVoiceDesignRecord): String {
            val genderLabel = when (normalizeProfileGender(record.gender)) {
                BookCharacterProfile.VOICE_GENDER_FEMALE -> "女声"
                BookCharacterProfile.VOICE_GENDER_MALE -> "男声"
                else -> "自然人声"
            }
            val ageLabel = when (normalizeProfileAgeBand(record.age)) {
                BookCharacterProfile.VOICE_AGE_CHILD -> "清脆稚嫩的孩童"
                BookCharacterProfile.VOICE_AGE_TEEN -> "清亮有朝气的少年"
                BookCharacterProfile.VOICE_AGE_YOUNG_ADULT -> "清晰自然的青年"
                BookCharacterProfile.VOICE_AGE_ADULT -> "沉稳厚实的成年"
                BookCharacterProfile.VOICE_AGE_ELDERLY -> "苍劲温厚的长者"
                else -> "吐字清晰的"
            }
            return "${ageLabel}${genderLabel}，音色立体有辨识度，咬字自然。"
        }

        internal fun normalizeProfileGender(raw: String?): String {
            val lower = raw?.trim()?.lowercase().orEmpty()
            return when {
                lower == "male" || lower == "m" || "男" in lower -> BookCharacterProfile.VOICE_GENDER_MALE
                lower == "female" || lower == "f" || "女" in lower -> BookCharacterProfile.VOICE_GENDER_FEMALE
                else -> BookCharacterProfile.VOICE_GENDER_UNKNOWN
            }
        }

        internal fun normalizeProfileAgeBand(raw: String?): String {
            val lower = raw?.trim()?.lowercase().orEmpty()
            return when {
                lower == "child" || "童" in lower || "幼" in lower || "孩" in lower ->
                    BookCharacterProfile.VOICE_AGE_CHILD
                lower == "teen" || "少年" in lower || "少女" in lower || "青春" in lower ->
                    BookCharacterProfile.VOICE_AGE_TEEN
                lower == "young_adult" || lower == "young" || "青年" in lower ->
                    BookCharacterProfile.VOICE_AGE_YOUNG_ADULT
                lower == "adult" || "中年" in lower || "成年" in lower || "成熟" in lower ->
                    BookCharacterProfile.VOICE_AGE_ADULT
                lower == "elderly" || lower == "old" || "老" in lower || "长者" in lower ->
                    BookCharacterProfile.VOICE_AGE_ELDERLY
                else -> BookCharacterProfile.VOICE_AGE_UNKNOWN
            }
        }
    }
}
