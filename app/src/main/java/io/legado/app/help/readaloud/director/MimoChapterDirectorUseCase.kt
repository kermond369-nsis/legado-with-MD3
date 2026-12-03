package io.legado.app.help.readaloud.director

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.AiTextGateway
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.MimoDirectorGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.AiCapability
import io.legado.app.domain.model.AiGenerateRequest
import io.legado.app.domain.model.AiGenerationParams
import io.legado.app.domain.model.AiMessage
import io.legado.app.domain.model.AiMessageRole
import io.legado.app.domain.model.AiModelConfig
import io.legado.app.domain.model.AiProtocol
import io.legado.app.domain.model.AiProviderConfig
import io.legado.app.domain.model.AiProviderPresets
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.SpeechAnalysisStatus
import io.legado.app.domain.model.readaloud.SpeechEmotion
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.mimo.ChapterDirectorScript
import io.legado.app.domain.model.readaloud.mimo.CharacterVoiceDesignRecord
import io.legado.app.domain.model.readaloud.mimo.DirectorCueAnnotation
import io.legado.app.domain.model.readaloud.mimo.MimoDirectorEventBus
import io.legado.app.domain.model.readaloud.mimo.VoiceDesignStatus
import io.legado.app.domain.model.settings.ReadAloudContentSplitMode
import io.legado.app.domain.usecase.ruleResolverVersion
import io.legado.app.feature.reader.core.readaloud.ReaderReadAloudChapter
import io.legado.app.feature.reader.core.source.ReaderChapterSourceParser
import io.legado.app.feature.reader.platform.AndroidReaderHtmlSemanticTextResolver
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.book.isLocal
import io.legado.app.help.config.ReadBookConfig
import io.legado.app.help.readaloud.cast.CastMemoryMirror
import io.legado.app.help.readaloud.mimo.ErrorSanitizer
import io.legado.app.help.readaloud.mimo.MimoProtocolHelper
import io.legado.app.help.readaloud.mimo.MimoTtsOptions
import io.legado.app.help.readaloud.segment.AiSpeechAtom
import io.legado.app.help.readaloud.segment.AiSpeechAtomizer
import io.legado.app.help.readaloud.segment.RuleBasedSpeechSegmenter
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * AI 整章剧本导演化 UseCase：
 * - 仅从已缓存/本地正文读取当前章与邻章上下文（严禁触发在线抓章）；
 * - 使用 [AiSpeechAtomizer] 生成不可变原子 ID，组装紧凑 Prompt 并通过 [AiTextGateway] 调用 LLM
 *   （用户未单独配文本 AI 时自动借用 MiMo 云 TTS Key + `mimo-v2.6-flash` 且关 thinking）；
 * - 执行零改写校验 + 引号内外错误合并拦截 + 局部漏标规则回填 + 音频标签白名单与语速词剥离；
 * - 落盘 Sidecar `ChapterDirectorScript`、同步管线 A `ChapterSpeechGateway` & `BookKnowledgeGateway`、
 *   发送 [MimoDirectorEventBus] 事件，并异步触发合格核心角色自动造音色锁盘。
 */
class MimoChapterDirectorUseCase internal constructor(
    private val directorGateway: MimoDirectorGateway,
    private val aiProfileGateway: AiProfileGateway,
    private val aiTextGateway: AiTextGateway,
    private val cloudTtsEngineGateway: CloudTtsEngineGateway,
    private val chapterSpeechGateway: ChapterSpeechGateway,
    private val bookKnowledgeGateway: BookKnowledgeGateway,
    private val readSettingsGateway: ReadSettingsGateway,
    private val roleVoiceDesignUseCase: MimoRoleVoiceDesignUseCase,
    private val bookCastMemoryProvider: suspend (String) -> String?,
    private val chapterListProvider: suspend (String) -> List<BookChapter>,
    private val chapterLoader: suspend (Book, BookChapter, ContentSplitPolicy) -> LoadedChapterContext?,
    private val autoDesignScope: CoroutineScope,
) {

    constructor(
        directorGateway: MimoDirectorGateway,
        aiProfileGateway: AiProfileGateway,
        aiTextGateway: AiTextGateway,
        cloudTtsEngineGateway: CloudTtsEngineGateway,
        chapterSpeechGateway: ChapterSpeechGateway,
        bookKnowledgeGateway: BookKnowledgeGateway,
        readSettingsGateway: ReadSettingsGateway,
        roleVoiceDesignUseCase: MimoRoleVoiceDesignUseCase,
    ) : this(
        directorGateway = directorGateway,
        aiProfileGateway = aiProfileGateway,
        aiTextGateway = aiTextGateway,
        cloudTtsEngineGateway = cloudTtsEngineGateway,
        chapterSpeechGateway = chapterSpeechGateway,
        bookKnowledgeGateway = bookKnowledgeGateway,
        readSettingsGateway = readSettingsGateway,
        roleVoiceDesignUseCase = roleVoiceDesignUseCase,
        bookCastMemoryProvider = { bookUrl ->
            withContext(Dispatchers.IO) {
                runCatching { appDb.bookCastMemoryDao.get(bookUrl)?.memory }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrNull()
            }
        },
        chapterListProvider = { bookUrl ->
            withContext(Dispatchers.IO) {
                appDb.bookChapterDao.getChapterList(bookUrl)
            }
        },
        chapterLoader = { book, chapter, splitPolicy ->
            loadCachedChapterContext(book, chapter, splitPolicy, readSettingsGateway)
        },
        autoDesignScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
                val detail = runCatching { ErrorSanitizer.sanitize(throwable.message ?: throwable.javaClass.simpleName) }
                    .getOrNull().orEmpty().ifBlank { "自动造音色后台异常" }
                runCatching { AppLog.put("MiMo 自动造音色协程异常: $detail", throwable) }
            },
        ),
    )

    data class OpeningScanResult(
        val scannedChapters: Int,
        val skippedUncachedChapters: Int,
        val discoveredCharacters: Int,
        val errors: List<String> = emptyList(),
    )

    internal data class LoadedChapterContext(
        val chapterTitle: String,
        val paragraphs: List<CanonicalSpeechParagraph>,
        val prevTailContext: String = "",
        val nextHeadContext: String = "",
    )

    suspend fun analyzeChapterByIndex(
        book: Book,
        chapterIndex: Int,
        splitPolicy: ContentSplitPolicy = ContentSplitPolicies.Paragraph,
        forceReanalyze: Boolean = true,
        preferredMimoEngineId: String? = null,
    ): Result<ChapterDirectorScript> = runCatching {
        val chapters = chapterListProvider(book.bookUrl)
        val target = chapters.firstOrNull { it.index == chapterIndex }
            ?: error("未找到第 ${chapterIndex + 1} 章目录")
        analyzeChapter(
            book = book,
            chapter = target,
            splitPolicy = splitPolicy,
            forceReanalyze = forceReanalyze,
            preferredMimoEngineId = preferredMimoEngineId,
        ).getOrThrow()
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun analyzeChapter(
        book: Book,
        chapter: BookChapter,
        paragraphs: List<CanonicalSpeechParagraph>? = null,
        splitPolicy: ContentSplitPolicy = ContentSplitPolicies.Paragraph,
        forceReanalyze: Boolean = false,
        preferredMimoEngineId: String? = null,
    ): Result<ChapterDirectorScript> = runCatching {
        val loaded = if (!paragraphs.isNullOrEmpty()) {
            val neighbors = loadNeighborSnippets(book, chapter.index)
            LoadedChapterContext(
                chapterTitle = chapter.title,
                paragraphs = paragraphs,
                prevTailContext = neighbors.first,
                nextHeadContext = neighbors.second,
            )
        } else {
            val base = chapterLoader(book, chapter, splitPolicy)
                ?: error("章节正文尚未缓存，跳过 AI 导演分析（不触发在线抓章）")
            if (base.prevTailContext.isBlank() && base.nextHeadContext.isBlank()) {
                val neighbors = loadNeighborSnippets(book, chapter.index)
                base.copy(
                    prevTailContext = neighbors.first,
                    nextHeadContext = neighbors.second,
                )
            } else {
                base
            }
        }
        analyzeParagraphs(
            bookUrl = book.bookUrl,
            chapterIndex = chapter.index,
            chapterTitle = loaded.chapterTitle,
            paragraphs = loaded.paragraphs,
            prevTailContext = loaded.prevTailContext,
            nextHeadContext = loaded.nextHeadContext,
            splitPolicy = splitPolicy,
            forceReanalyze = forceReanalyze,
            triggerAutoVoiceDesign = true,
            preferredMimoEngineId = preferredMimoEngineId,
        ).getOrThrow()
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun analyzeParagraphs(
        bookUrl: String,
        chapterIndex: Int,
        chapterTitle: String,
        paragraphs: List<CanonicalSpeechParagraph>,
        prevTailContext: String = "",
        nextHeadContext: String = "",
        splitPolicy: ContentSplitPolicy = ContentSplitPolicies.Paragraph,
        forceReanalyze: Boolean = false,
        triggerAutoVoiceDesign: Boolean = true,
        preferredMimoEngineId: String? = null,
    ): Result<ChapterDirectorScript> = runCatching {
        require(bookUrl.isNotBlank()) { "bookUrl 不能为空" }
        val nonEmptyParagraphs = paragraphs.filter { it.text.isNotEmpty() }
        require(nonEmptyParagraphs.isNotEmpty()) { "章节正文为空" }

        val contentHash = SpeechIdentity.chapterContentHash(paragraphs)
        val existingScript = directorGateway.getChapterScript(bookUrl, chapterIndex)
        if (!forceReanalyze &&
            existingScript != null &&
            existingScript.contentHash == contentHash &&
            existingScript.annotations.isNotEmpty()
        ) {
            return@runCatching existingScript
        }
        val isFirstAnalysisForContent = existingScript == null || existingScript.contentHash != contentHash

        val modelCandidates = resolveDirectorModels(preferredMimoEngineId)
        if (modelCandidates.isEmpty()) {
            error("未配置可用的 AI 文本模型或 MiMo 云 TTS Key")
        }
        var activeModel = modelCandidates.first()
        var fallbackModel = modelCandidates.getOrNull(1)

        val atoms = nonEmptyParagraphs.flatMap(AiSpeechAtomizer::atomize)
        require(atoms.isNotEmpty()) { "章节无可用朗读原子" }

        val knownRecords = directorGateway.getBookCharacters(bookUrl)
        val knownProfiles = bookKnowledgeGateway.getCharacterProfiles(bookUrl, 200)
            .filter { it.status == BookCharacterProfile.STATUS_ACTIVE }
        val castMemory = bookCastMemoryProvider(bookUrl)?.trim()?.take(MAX_CAST_MEMORY_CHARS).orEmpty()

        val paragraphsByIndex = nonEmptyParagraphs.associateBy(CanonicalSpeechParagraph::index)
        val atomChunks = chunkAtomsPreservingParagraphs(atoms, MAX_CHUNK_CHARS)

        val allResolvedSpans = mutableListOf<ResolvedAtomSpan>()
        val discoveredRawCharacters = mutableListOf<RawAiCharacter>()

        for ((chunkIdx, chunk) in atomChunks.withIndex()) {
            val chunkResult = analyzeChunkWithResilience(
                chunk = chunk,
                chunkIndex = chunkIdx,
                totalChunks = atomChunks.size,
                chapterTitle = chapterTitle,
                knownRecords = knownRecords,
                knownProfiles = knownProfiles,
                castMemory = castMemory,
                prevTailContext = if (chunkIdx == 0) prevTailContext.takeLast(NEIGHBOR_CONTEXT_CHARS) else "",
                nextHeadContext = if (chunkIdx == atomChunks.lastIndex) nextHeadContext.take(NEIGHBOR_CONTEXT_CHARS) else "",
                paragraphsByIndex = paragraphsByIndex,
                primaryModel = activeModel,
                fallbackModel = fallbackModel,
                allowSubChunkSplit = true,
            )
            activeModel = chunkResult.usedModel
            if (activeModel == fallbackModel) {
                fallbackModel = null
            }
            discoveredRawCharacters += chunkResult.characters
            allResolvedSpans += chunkResult.spans
        }

        val sortedSpans = allResolvedSpans.sortedWith(
            compareBy(ResolvedAtomSpan::paragraphIndex, ResolvedAtomSpan::start, ResolvedAtomSpan::end),
        )

        val now = System.currentTimeMillis()
        val updatedCharacters = mergeAndPersistCharacters(
            bookUrl = bookUrl,
            existingRecords = knownRecords,
            existingProfiles = knownProfiles,
            rawCharacters = discoveredRawCharacters,
            spans = sortedSpans,
            incrementDialogueCounts = isFirstAnalysisForContent,
            now = now,
        )
        val recordByNameOrAlias = buildCharacterLookup(updatedCharacters)

        val finalAnnotations = sortedSpans.map { span ->
            val matchedRecord = if (span.segmentType == DirectorCueAnnotation.TYPE_NARRATOR) {
                null
            } else {
                lookupCharacter(span.speakerName, recordByNameOrAlias)
            }
            DirectorCueAnnotation(
                chapterStart = span.chapterStart,
                chapterEnd = span.chapterEnd,
                speakerName = matchedRecord?.characterName ?: span.speakerName,
                segmentType = span.segmentType,
                directorInstruction = span.directorInstruction,
                audioTags = span.audioTags,
                characterKey = matchedRecord?.characterKey,
                emotion = span.emotion.ifBlank { null },
            )
        }

        val script = ChapterDirectorScript(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            annotations = finalAnnotations,
            generatedAtMs = now,
            modelId = activeModel.modelId,
        )

        syncPipelineAChapterSpeech(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            splitPolicy = splitPolicy,
            spans = sortedSpans,
            recordByNameOrAlias = recordByNameOrAlias,
            now = now,
        )
        directorGateway.saveChapterScript(script)
        MimoDirectorEventBus.emit(bookUrl, chapterIndex, contentHash)

        if (triggerAutoVoiceDesign) {
            triggerEligibleAutoVoiceDesign(bookUrl, updatedCharacters)
        }
        script
    }.onFailure { if (it is CancellationException) throw it }

    /**
     * 冷启动一键扫描前几章（仅扫描已缓存/本地正文，绝不触发在线抓章）发现并建档角色。
     */
    suspend fun scanOpeningChapters(
        book: Book,
        maxChapters: Int = DEFAULT_SCAN_CHAPTERS,
        splitPolicy: ContentSplitPolicy = ContentSplitPolicies.Paragraph,
    ): Result<OpeningScanResult> = runCatching {
        val targetLimit = maxChapters.coerceIn(1, MAX_SCAN_CHAPTERS)
        val chapters = chapterListProvider(book.bookUrl).filterNot(BookChapter::isVolume)
        var scanned = 0
        var skipped = 0
        val errors = mutableListOf<String>()

        for (chapter in chapters) {
            if (scanned >= targetLimit) break
            val loaded = chapterLoader(book, chapter, splitPolicy)
            if (loaded == null || loaded.paragraphs.isEmpty()) {
                skipped++
                continue
            }
            val res = analyzeParagraphs(
                bookUrl = book.bookUrl,
                chapterIndex = chapter.index,
                chapterTitle = loaded.chapterTitle,
                paragraphs = loaded.paragraphs,
                prevTailContext = loaded.prevTailContext,
                nextHeadContext = loaded.nextHeadContext,
                splitPolicy = splitPolicy,
                forceReanalyze = false,
                triggerAutoVoiceDesign = true,
            )
            if (res.isSuccess) {
                scanned++
            } else {
                errors += "第${chapter.index + 1}章: ${ErrorSanitizer.sanitize(res.exceptionOrNull()?.message, 120)}"
            }
        }
        val characters = directorGateway.getBookCharacters(book.bookUrl)
        OpeningScanResult(
            scannedChapters = scanned,
            skippedUncachedChapters = skipped,
            discoveredCharacters = characters.size,
            errors = errors,
        )
    }.onFailure { if (it is CancellationException) throw it }

    private data class ChunkAnalysisOutcome(
        val usedModel: AiModelConfig,
        val characters: List<RawAiCharacter>,
        val spans: List<ResolvedAtomSpan>,
    )

    private suspend fun analyzeChunkWithResilience(
        chunk: List<AiSpeechAtom>,
        chunkIndex: Int,
        totalChunks: Int,
        chapterTitle: String,
        knownRecords: List<CharacterVoiceDesignRecord>,
        knownProfiles: List<BookCharacterProfile>,
        castMemory: String,
        prevTailContext: String,
        nextHeadContext: String,
        paragraphsByIndex: Map<Int, CanonicalSpeechParagraph>,
        primaryModel: AiModelConfig,
        fallbackModel: AiModelConfig?,
        allowSubChunkSplit: Boolean,
    ): ChunkAnalysisOutcome {
        val userPayload = buildChunkPromptPayload(
            chapterTitle = chapterTitle,
            chunkIndex = chunkIndex,
            totalChunks = totalChunks,
            knownRecords = knownRecords,
            knownProfiles = knownProfiles,
            castMemory = castMemory,
            prevTailContext = prevTailContext,
            nextHeadContext = nextHeadContext,
            atoms = chunk,
        )

        var usedModel = primaryModel
        val responseText = try {
            requestDirectorCompletion(usedModel, userPayload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (primaryError: Throwable) {
            if (fallbackModel != null) {
                val sanitized = runCatching { ErrorSanitizer.sanitize(primaryError.message) }.getOrNull().orEmpty()
                runCatching {
                    AppLog.put("MiMo 导演主文本模型失败，自动回落借用 MiMo Key (${fallbackModel.modelId}): $sanitized", primaryError)
                }
                usedModel = fallbackModel
                requestDirectorCompletion(usedModel, userPayload)
            } else {
                throw primaryError
            }
        }

        val parsed = runCatching { parseDirectorJson(responseText) }
        if (parsed.isSuccess) {
            val result = parsed.getOrThrow()
            return ChunkAnalysisOutcome(
                usedModel = usedModel,
                characters = result.characters,
                spans = validateAndRepairChunk(
                    atoms = chunk,
                    paragraphsByIndex = paragraphsByIndex,
                    rawSegments = result.segments,
                ),
            )
        }

        // 若单块输出仍因长度或格式导致解析失败且包含多段，按段拆半重试一次
        val distinctParagraphs = chunk.map(AiSpeechAtom::paragraphIndex).distinct()
        if (allowSubChunkSplit && distinctParagraphs.size > 1) {
            val splitPoint = distinctParagraphs.size / 2
            val firstParagraphSet = distinctParagraphs.take(splitPoint).toHashSet()
            val leftChunk = chunk.filter { it.paragraphIndex in firstParagraphSet }
            val rightChunk = chunk.filter { it.paragraphIndex !in firstParagraphSet }
            if (leftChunk.isNotEmpty() && rightChunk.isNotEmpty()) {
                val leftOutcome = analyzeChunkWithResilience(
                    chunk = leftChunk,
                    chunkIndex = chunkIndex,
                    totalChunks = totalChunks,
                    chapterTitle = chapterTitle,
                    knownRecords = knownRecords,
                    knownProfiles = knownProfiles,
                    castMemory = castMemory,
                    prevTailContext = prevTailContext,
                    nextHeadContext = "",
                    paragraphsByIndex = paragraphsByIndex,
                    primaryModel = usedModel,
                    fallbackModel = null,
                    allowSubChunkSplit = false,
                )
                val rightOutcome = analyzeChunkWithResilience(
                    chunk = rightChunk,
                    chunkIndex = chunkIndex,
                    totalChunks = totalChunks,
                    chapterTitle = chapterTitle,
                    knownRecords = knownRecords,
                    knownProfiles = knownProfiles,
                    castMemory = castMemory,
                    prevTailContext = "",
                    nextHeadContext = nextHeadContext,
                    paragraphsByIndex = paragraphsByIndex,
                    primaryModel = leftOutcome.usedModel,
                    fallbackModel = null,
                    allowSubChunkSplit = false,
                )
                return ChunkAnalysisOutcome(
                    usedModel = rightOutcome.usedModel,
                    characters = leftOutcome.characters + rightOutcome.characters,
                    spans = leftOutcome.spans + rightOutcome.spans,
                )
            }
        }

        throw parsed.exceptionOrNull() ?: IllegalStateException("AI 导演返回内容不含有效 JSON 对象")
    }

    private suspend fun requestDirectorCompletion(
        model: AiModelConfig,
        userPayload: String,
    ): String = aiTextGateway.generate(
        AiGenerateRequest(
            model = model,
            messages = listOf(
                AiMessage(AiMessageRole.SYSTEM, DIRECTOR_SYSTEM_PROMPT),
                AiMessage(AiMessageRole.USER, userPayload),
            ),
            params = AiGenerationParams(
                temperature = 0.1f,
                maxOutputTokens = LLM_MAX_OUTPUT_TOKENS,
                reasoningLevel = AiReasoningLevel.OFF,
            ),
            timeoutMillis = LLM_TIMEOUT_MS,
        ),
    ).getOrThrow().text

    private suspend fun resolveDirectorModels(preferredMimoEngineId: String? = null): List<AiModelConfig> {
        val candidates = mutableListOf<AiModelConfig>()
        val configured = aiProfileGateway.getTaskPreset(AiTaskType.ANALYZE_SPEECH)?.model
            ?.takeIf {
                it.provider.baseUrl.isNotBlank() &&
                    it.provider.apiKey.isNotBlank() &&
                    it.modelId.isNotBlank()
            }
            ?: aiProfileGateway.getTaskPreset(AiTaskType.CHAT)?.model
                ?.takeIf {
                    it.provider.baseUrl.isNotBlank() &&
                        it.provider.apiKey.isNotBlank() &&
                        it.modelId.isNotBlank()
                }
        if (configured != null) {
            candidates += configured
        }

        val borrowed = resolveBorrowedMimoModel(
            preferredMimoEngineId = preferredMimoEngineId,
            throwOnMismatch = candidates.isEmpty(),
        )
        if (borrowed != null) {
            val duplicate = candidates.any {
                it.provider.baseUrl.trimEnd('/').equals(borrowed.provider.baseUrl.trimEnd('/'), ignoreCase = true) &&
                    it.provider.apiKey.trim() == borrowed.provider.apiKey.trim() &&
                    it.modelId.equals(borrowed.modelId, ignoreCase = true)
            }
            if (!duplicate) {
                candidates += borrowed
            }
        }
        return candidates
    }

    private suspend fun resolveBorrowedMimoModel(
        preferredMimoEngineId: String?,
        throwOnMismatch: Boolean,
    ): AiModelConfig? {
        val preferred = preferredMimoEngineId?.takeIf { it.isNotBlank() }?.let { id ->
            cloudTtsEngineGateway.get(id)
                ?.takeIf { it.provider == CloudTtsProviderType.Mimo && it.apiKey.isNotBlank() }
        }
        val mimoEngine = preferred ?: cloudTtsEngineGateway.getAll()
            .filter { it.provider == CloudTtsProviderType.Mimo && it.apiKey.isNotBlank() }
            .let { list -> list.firstOrNull { it.enabled } ?: list.firstOrNull() }
            ?: return null
        val options = MimoTtsOptions.parse(mimoEngine.optionsJson)
        val endpoint = MimoProtocolHelper.resolveEndpoint(
            apiKey = mimoEngine.apiKey,
            configuredBaseUrl = mimoEngine.baseUrl,
            keyKindOption = options.resolvedKeyKind,
        )
        if (endpoint.mismatchError != null) {
            if (throwOnMismatch) error(endpoint.mismatchError)
            return null
        }
        return AiModelConfig(
            id = "mimo-director-borrowed:${mimoEngine.id}",
            provider = AiProviderConfig(
                id = "xiaomi_mimo",
                name = "Xiaomi MiMo",
                protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS,
                baseUrl = endpoint.baseUrl,
                apiKey = mimoEngine.apiKey,
            ),
            displayName = "MiMo V2.6 Flash",
            modelId = AiProviderPresets.DEFAULT_MIMO_FAST_MODEL,
            capabilities = setOf(AiCapability.REASONING, AiCapability.STREAMING),
            defaultParams = AiGenerationParams(
                temperature = 0.1f,
                maxOutputTokens = LLM_MAX_OUTPUT_TOKENS,
                reasoningLevel = AiReasoningLevel.OFF,
            ),
        )
    }

    private suspend fun mergeAndPersistCharacters(
        bookUrl: String,
        existingRecords: List<CharacterVoiceDesignRecord>,
        existingProfiles: List<BookCharacterProfile>,
        rawCharacters: List<RawAiCharacter>,
        spans: List<ResolvedAtomSpan>,
        incrementDialogueCounts: Boolean,
        now: Long,
    ): List<CharacterVoiceDesignRecord> {
        val byKey = linkedMapOf<String, CharacterVoiceDesignRecord>()
        existingRecords.forEach { byKey[it.characterKey] = it }

        val lookup = buildCharacterLookup(byKey.values.toList()).toMutableMap()
        val profilesByName = existingProfiles.associateBy { normalizeNameKey(it.name) }

        val chapterDialogueCounts = linkedMapOf<String, Int>()
        spans.forEach { span ->
            if (span.segmentType != DirectorCueAnnotation.TYPE_NARRATOR && span.speakerName.isNotBlank()) {
                val cleanedSpeaker = cleanSpeakerName(span.speakerName)
                if (cleanedSpeaker.isNotEmpty() && cleanedSpeaker != NARRATOR_SPEAKER) {
                    val existing = lookupCharacter(cleanedSpeaker, lookup)
                    val targetKey = existing?.characterKey ?: canonicalCharacterKey(cleanedSpeaker)
                    chapterDialogueCounts[targetKey] = (chapterDialogueCounts[targetKey] ?: 0) + 1
                    if (existing == null && targetKey !in byKey) {
                        val isThrowaway = CastMemoryMirror.isThrowawayExtra(cleanedSpeaker)
                        val record = CharacterVoiceDesignRecord(
                            bookUrl = bookUrl,
                            characterKey = targetKey,
                            characterName = cleanedSpeaker,
                            isExtra = isThrowaway,
                            dialogueCount = 0,
                            status = if (isThrowaway) VoiceDesignStatus.FALLBACK_PRESET else VoiceDesignStatus.UNASSIGNED,
                            updatedAtMs = now,
                            profileId = profilesByName[targetKey]?.id,
                        )
                        byKey[targetKey] = record
                        registerLookup(record, lookup)
                    }
                }
            }
        }

        rawCharacters.forEach { raw ->
            val name = cleanSpeakerName(raw.name)
            if (name.isEmpty() || name == NARRATOR_SPEAKER) return@forEach
            val matched = lookupCharacter(name, lookup)
                ?: raw.aliases.firstNotNullOfOrNull { alias -> lookupCharacter(alias, lookup) }
            val key = matched?.characterKey ?: canonicalCharacterKey(name)
            val current = matched ?: byKey[key]
            val incomingAliases = raw.aliases
                .map(::cleanSpeakerName)
                .filter { it.isNotEmpty() && it != (current?.characterName ?: name) }
                .distinct()
                .take(MAX_ALIASES)
            val mergedAliases = ((current?.aliases.orEmpty()) + incomingAliases)
                .filter { it != (current?.characterName ?: name) }
                .distinct()
                .take(MAX_ALIASES)
            val mergedGender = current?.gender?.takeIf { it.isNotBlank() && it != "unknown" }
                ?: raw.gender?.takeIf { it.isNotBlank() && it != "unknown" }
            val mergedAge = current?.age?.takeIf { it.isNotBlank() && it != "unknown" }
                ?: raw.age?.takeIf { it.isNotBlank() && it != "unknown" }
            val cleanedPrompt = MimoProtocolHelper.stripSpeedWords(raw.voiceDesignPrompt).take(200)
            val mergedPrompt = when {
                current != null && (current.userLocked || current.voiceDesignPrompt.isNotBlank()) ->
                    current.voiceDesignPrompt
                cleanedPrompt.isNotBlank() -> cleanedPrompt
                else -> current?.voiceDesignPrompt.orEmpty()
            }
            val throwaway = CastMemoryMirror.isThrowawayExtra(current?.characterName ?: name)
            val mergedIsExtra = when {
                current != null && (current.userLocked || current.status == VoiceDesignStatus.LOCKED) -> false
                current != null && !current.isExtra && !throwaway -> false
                else -> raw.isExtra || throwaway
            }
            val existingProfileId = current?.profileId
                ?: profilesByName[canonicalCharacterKey(current?.characterName ?: name)]?.id
            val updated = (current ?: CharacterVoiceDesignRecord(
                bookUrl = bookUrl,
                characterKey = key,
                characterName = name,
            )).copy(
                aliases = mergedAliases,
                gender = mergedGender,
                age = mergedAge,
                isExtra = mergedIsExtra,
                voiceDesignPrompt = mergedPrompt,
                status = if (mergedIsExtra && current == null) {
                    VoiceDesignStatus.FALLBACK_PRESET
                } else {
                    current?.status ?: VoiceDesignStatus.UNASSIGNED
                },
                profileId = existingProfileId,
                updatedAtMs = now,
            )
            byKey[key] = updated
            registerLookup(updated, lookup)
        }

        val finalRecords = mutableListOf<CharacterVoiceDesignRecord>()
        for ((key, record) in byKey) {
            val delta = chapterDialogueCounts[key] ?: 0
            val nextDialogueCount = if (incrementDialogueCounts) {
                record.dialogueCount + delta
            } else {
                maxOf(record.dialogueCount, delta)
            }
            val resolvedIsExtra = if (record.userLocked || record.status == VoiceDesignStatus.LOCKED) {
                false
            } else {
                record.isExtra
            }
            var nextRecord = record.copy(
                dialogueCount = nextDialogueCount,
                isExtra = resolvedIsExtra,
                updatedAtMs = if (delta > 0 || record.updatedAtMs == now) now else record.updatedAtMs,
            )
            if (delta > 0 || !resolvedIsExtra) {
                val profileId = ensureBookCharacterProfile(nextRecord, existingProfiles, now)
                if (profileId != nextRecord.profileId) {
                    nextRecord = nextRecord.copy(profileId = profileId, updatedAtMs = now)
                }
            }
            directorGateway.upsertCharacter(nextRecord)
            finalRecords += nextRecord
        }
        return finalRecords
    }

    private suspend fun ensureBookCharacterProfile(
        record: CharacterVoiceDesignRecord,
        existingProfiles: List<BookCharacterProfile>,
        now: Long,
    ): String {
        val existing = existingProfiles.firstOrNull { profile ->
            (!record.profileId.isNullOrBlank() && profile.id == record.profileId) ||
                profile.name == record.characterName
        }
        val gender = MimoRoleVoiceDesignUseCase.normalizeProfileGender(record.gender)
        val ageBand = MimoRoleVoiceDesignUseCase.normalizeProfileAgeBand(record.age)
        if (existing != null) {
            val next = existing.copy(
                aliasesJson = if (existing.aliasesJson == "[]" && record.aliases.isNotEmpty()) {
                    GSON.toJson(record.aliases.take(MAX_ALIASES))
                } else {
                    existing.aliasesJson
                },
                voiceGender = if (existing.voiceGender == BookCharacterProfile.VOICE_GENDER_UNKNOWN &&
                    gender != BookCharacterProfile.VOICE_GENDER_UNKNOWN
                ) gender else existing.voiceGender,
                voiceAgeBand = if (existing.voiceAgeBand == BookCharacterProfile.VOICE_AGE_UNKNOWN &&
                    ageBand != BookCharacterProfile.VOICE_AGE_UNKNOWN
                ) ageBand else existing.voiceAgeBand,
                personality = existing.personality.ifBlank { record.voiceDesignPrompt.take(120) },
                status = BookCharacterProfile.STATUS_ACTIVE,
                updatedAt = now,
            )
            if (next != existing) {
                bookKnowledgeGateway.upsertCharacterProfile(next)
            }
            return existing.id
        }
        val id = "mimo-char:${MimoProtocolHelper.sha256Hex("${record.bookUrl}\u0000${record.characterKey}").take(24)}"
        bookKnowledgeGateway.upsertCharacterProfile(
            BookCharacterProfile(
                id = id,
                bookUrl = record.bookUrl,
                name = record.characterName,
                aliasesJson = GSON.toJson(record.aliases.take(MAX_ALIASES)),
                voiceGender = gender,
                voiceAgeBand = ageBand,
                personality = record.voiceDesignPrompt.take(120),
                status = BookCharacterProfile.STATUS_ACTIVE,
                source = BookCharacterProfile.SOURCE_AI,
                confidence = 0.9f,
                createdAt = now,
                updatedAt = now,
            ),
        )
        return id
    }

    private suspend fun syncPipelineAChapterSpeech(
        bookUrl: String,
        chapterIndex: Int,
        contentHash: String,
        splitPolicy: ContentSplitPolicy,
        spans: List<ResolvedAtomSpan>,
        recordByNameOrAlias: Map<String, CharacterVoiceDesignRecord>,
        now: Long,
    ) {
        val resolverVersion = ruleResolverVersion(splitPolicy)
        val analysisId = SpeechIdentity.analysisId(
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = resolverVersion,
        )
        val segments = spans.map { span ->
            val roleType = when (span.segmentType) {
                DirectorCueAnnotation.TYPE_NARRATOR -> SpeechRoleType.Narrator
                DirectorCueAnnotation.TYPE_DIALOGUE -> SpeechRoleType.Character
                DirectorCueAnnotation.TYPE_THOUGHT -> SpeechRoleType.Thought
                else -> SpeechRoleType.Unknown
            }
            val character = if (roleType == SpeechRoleType.Narrator) {
                null
            } else {
                lookupCharacter(span.speakerName, recordByNameOrAlias)
            }
            ChapterSpeechSegment(
                id = SpeechIdentity.segmentId(
                    analysisId = analysisId,
                    paragraphIndex = span.paragraphIndex,
                    start = span.start,
                    end = span.end,
                ),
                analysisId = analysisId,
                bookUrl = bookUrl,
                chapterIndex = chapterIndex,
                paragraphIndex = span.paragraphIndex,
                start = span.start,
                end = span.end,
                chapterPosition = span.chapterStart,
                text = span.text,
                roleType = roleType,
                characterId = if (roleType == SpeechRoleType.Narrator) null else character?.profileId,
                characterName = if (roleType == SpeechRoleType.Narrator) "" else {
                    character?.characterName ?: span.speakerName.takeUnless { it == NARRATOR_SPEAKER }.orEmpty()
                },
                emotion = span.emotion,
                confidence = if (span.repairedByRule) 0.72f else 0.95f,
                source = SpeechResolutionSource.Ai,
                userLocked = false,
                createdAt = now,
                updatedAt = now,
            )
        }
        val status = if (segments.any {
                it.characterId == null &&
                    (it.roleType == SpeechRoleType.Character || it.roleType == SpeechRoleType.Thought)
            }
        ) {
            SpeechAnalysisStatus.Partial
        } else {
            SpeechAnalysisStatus.Success
        }
        val analysis = ChapterSpeechAnalysis(
            id = analysisId,
            bookUrl = bookUrl,
            chapterIndex = chapterIndex,
            contentHash = contentHash,
            resolverVersion = resolverVersion,
            characterRevision = "",
            status = status,
            error = "",
            createdAt = now,
            updatedAt = now,
        )
        chapterSpeechGateway.saveAnalysis(analysis, segments)
    }

    private fun triggerEligibleAutoVoiceDesign(
        bookUrl: String,
        characters: List<CharacterVoiceDesignRecord>,
    ) {
        val lockedCount = MimoRoleVoiceDesignUseCase.countLockedCustomVoices(characters)
        val candidates = characters
            .filter { MimoRoleVoiceDesignUseCase.isEligibleForAutoVoiceDesign(it, lockedCount) }
            .sortedByDescending { it.dialogueCount }
            .take(MAX_AUTO_DESIGNS_PER_CHAPTER)
        if (candidates.isEmpty()) return
        autoDesignScope.launch {
            for (record in candidates) {
                try {
                    roleVoiceDesignUseCase.ensureAutoLockedIfEligible(bookUrl, record.characterKey)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Throwable) {
                    val detail = runCatching { ErrorSanitizer.sanitize(error.message) }.getOrNull().orEmpty()
                    runCatching {
                        AppLog.put("MiMo 自动造音色失败(${record.characterName}): $detail", error)
                    }
                }
            }
        }
    }

    private suspend fun loadNeighborSnippets(
        book: Book,
        chapterIndex: Int,
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        val chapters = runCatching { chapterListProvider(book.bookUrl) }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(emptyList())
        val prev = chapters.firstOrNull { it.index == chapterIndex - 1 && !it.isVolume }
        val next = chapters.firstOrNull { it.index == chapterIndex + 1 && !it.isVolume }
        val prevTail = prev?.let { readCachedPlainText(book, it)?.takeLast(NEIGHBOR_CONTEXT_CHARS) }.orEmpty()
        val nextHead = next?.let { readCachedPlainText(book, it)?.take(NEIGHBOR_CONTEXT_CHARS) }.orEmpty()
        prevTail to nextHead
    }

    private fun readCachedPlainText(book: Book, chapter: BookChapter): String? = runCatching {
        if (!book.isLocal && !BookHelp.hasContent(book, chapter)) return@runCatching null
        val raw = BookHelp.getContent(book, chapter) ?: return@runCatching null
        if (raw.isBlank()) return@runCatching null
        ContentProcessor.get(book.name, book.origin)
            .getContent(book, chapter, raw, includeTitle = false)
            .textList
            .joinToString("\n")
    }.onFailure { if (it is CancellationException) throw it }.getOrNull()

    internal data class RawAiCharacter(
        val name: String,
        val aliases: List<String> = emptyList(),
        val gender: String? = null,
        val age: String? = null,
        val isExtra: Boolean = false,
        val voiceDesignPrompt: String = "",
    )

    internal data class RawAiSegment(
        val atomIds: List<String>,
        val segmentType: String,
        val speakerName: String,
        val emotion: String,
        val directorInstruction: String?,
        val audioTags: List<String>,
    )

    internal data class ParsedDirectorResponse(
        val characters: List<RawAiCharacter>,
        val segments: List<RawAiSegment>,
    )

    internal data class ResolvedAtomSpan(
        val paragraphIndex: Int,
        val start: Int,
        val end: Int,
        val chapterStart: Int,
        val chapterEnd: Int,
        val text: String,
        val segmentType: String,
        val speakerName: String,
        val emotion: String,
        val directorInstruction: String?,
        val audioTags: List<String>,
        val inQuote: Boolean,
        val repairedByRule: Boolean = false,
    )

    companion object {
        private const val NARRATOR_SPEAKER = "旁白"
        internal const val MAX_CHUNK_CHARS = 2_400
        private const val MAX_CAST_MEMORY_CHARS = 1_500
        private const val NEIGHBOR_CONTEXT_CHARS = 800
        private const val MAX_ALIASES = 6
        private const val DEFAULT_SCAN_CHAPTERS = 3
        private const val MAX_SCAN_CHAPTERS = 10
        private const val MAX_AUTO_DESIGNS_PER_CHAPTER = 3
        internal const val LLM_TIMEOUT_MS = 90_000L
        internal const val LLM_MAX_OUTPUT_TOKENS = 8_192
        internal val WHITESPACE_REGEX = Regex("""\s+""")

        private val QUOTE_PAIRS = mapOf(
            '“' to '”',
            '‘' to '’',
            '「' to '」',
            '『' to '』',
            '"' to '"',
            '\'' to '\'',
        )

        private val DIRECTOR_SYSTEM_PROMPT = """
你是中文有声书剧本导演。请为给定小说章节的不可变文本原子(atoms)标注说话人、表演导演指令与可选音效标签，并提取本章出场人物的音色白描。
严格规则：
1. 仅输出一个合法 JSON 对象，禁止 Markdown 代码块围栏与额外解释。
2. 绝对禁止改写、删减、发明原文文字！每个输出 segment 只能通过 atomIds 引用输入 atoms，必须按输入顺序覆盖每一个 atom 且不重复、不跨段落。同一段落中连续的同说话人旁白或对白原子请尽量合并到同一个 segment 的 atomIds 数组中以保持 JSON 紧凑。
3. 严禁将引号内对白与引号外提示语/旁白合并到同一个 segment！例如「张三冷笑道：」和「“你逃不掉的。”」必须分成两个 segment。
4. 平淡无情绪起伏的普通旁白，director 请留空字符串 ""（不要硬写情绪指导）。
5. director 与 voiceDesignPrompt 中严禁出现任何语速词（如“语速加快/放慢/慢速/快速”），只描述音色质感、年龄性别、语气与情绪。
6. audioTags 为可选数组，最多 2 个，且必须严格从以下白名单中选取：[轻笑]、[叹气]、[吸气]、[哽咽]、[抽泣]、[笑声]、[咳嗽]、[清嗓]、[耳语]。无必要时返回 []。
7. 龙套/编号路人/一次性无名角色（如“路人甲”“守卫”“店小二”）将 isExtra 标为 true。
输出 JSON Schema：
{"characters":[{"name":"角色主名","aliases":["别名"],"gender":"male|female|unknown","age":"child|teen|young_adult|adult|elderly|unknown","isExtra":false,"voiceDesignPrompt":"1-2句中文音色白描，不含语速词"}],"segments":[{"atomIds":["p0:0:8"],"type":"narrator|dialogue|thought","speaker":"旁白或角色主名","emotion":"neutral|cheerful|sad|angry|fearful|surprised|disgusted|whispering|calm","director":"简短中文表演指导，平淡旁白留空","audioTags":[]}]}
        """.trimIndent()

        private fun loadCachedChapterContext(
            book: Book,
            chapter: BookChapter,
            splitPolicy: ContentSplitPolicy,
            readSettingsGateway: ReadSettingsGateway,
        ): LoadedChapterContext? {
            if (!book.isLocal && !BookHelp.hasContent(book, chapter)) return null
            val raw = BookHelp.getContent(book, chapter) ?: return null
            if (raw.isBlank()) return null
            val processor = ContentProcessor.get(book.name, book.origin)
            val processed = processor.getContent(
                book = book,
                chapter = chapter,
                content = raw,
                includeTitle = false,
                paragraphIndent = ReadBookConfig.paragraphIndent,
                includePresentation = true,
            )
            val source = ReaderChapterSourceParser.parse(
                chapterIndex = chapter.index,
                title = chapter.title,
                paragraphs = processed.textList,
                localPresentation = processed.presentation,
                includeTitle = false,
                adaptSpecialStyle = readSettingsGateway.currentSettings.adaptSpecialStyle,
                htmlSemanticTextResolver = AndroidReaderHtmlSemanticTextResolver,
                castLabels = emptyMap(),
                bgmScenes = emptyMap(),
            )
            val readAloudChapter = ReaderReadAloudChapter.create(
                chapterIndex = chapter.index,
                title = chapter.title,
                semanticContent = source.semanticContent,
                pageStarts = listOf(0),
                contentSplitMode = ReadAloudContentSplitMode.Paragraph,
            )
            val paragraphs = readAloudChapter.canonicalSpeechParagraphs(
                splitByPage = false,
                policy = splitPolicy,
            )
            if (paragraphs.isEmpty()) return null
            return LoadedChapterContext(
                chapterTitle = chapter.title,
                paragraphs = paragraphs,
            )
        }

        internal fun buildChunkPromptPayload(
            chapterTitle: String,
            chunkIndex: Int,
            totalChunks: Int,
            knownRecords: List<CharacterVoiceDesignRecord>,
            knownProfiles: List<BookCharacterProfile>,
            castMemory: String,
            prevTailContext: String,
            nextHeadContext: String,
            atoms: List<AiSpeechAtom>,
        ): String {
            val characterMaps = linkedMapOf<String, Map<String, Any?>>()
            knownRecords.take(60).forEach { record ->
                characterMaps[canonicalCharacterKey(record.characterName)] = mapOf(
                    "name" to record.characterName,
                    "aliases" to record.aliases.take(MAX_ALIASES),
                    "gender" to (record.gender ?: "unknown"),
                    "age" to (record.age ?: "unknown"),
                    "isExtra" to record.isExtra,
                )
            }
            knownProfiles.take(60).forEach { profile ->
                val key = canonicalCharacterKey(profile.name)
                if (key !in characterMaps) {
                    val aliases = runCatching {
                        GSON.fromJson(profile.aliasesJson, Array<String>::class.java)?.toList().orEmpty()
                    }.getOrDefault(emptyList()).take(MAX_ALIASES)
                    characterMaps[key] = mapOf(
                        "name" to profile.name,
                        "aliases" to aliases,
                        "gender" to profile.voiceGender,
                        "age" to profile.voiceAgeBand,
                        "isExtra" to CastMemoryMirror.isThrowawayExtra(profile.name),
                    )
                }
            }
            val payload = linkedMapOf<String, Any?>(
                "chapterTitle" to chapterTitle,
                "chunk" to "${chunkIndex + 1}/$totalChunks",
                "knownCharacters" to characterMaps.values.toList(),
                "atoms" to atoms.map { mapOf("id" to it.id, "text" to it.text) },
            )
            if (castMemory.isNotBlank()) {
                payload["bookCastMemory"] = castMemory.take(MAX_CAST_MEMORY_CHARS)
            }
            if (prevTailContext.isNotBlank()) {
                payload["prevChapterTailReadOnly"] = prevTailContext.takeLast(NEIGHBOR_CONTEXT_CHARS)
            }
            if (nextHeadContext.isNotBlank()) {
                payload["nextChapterHeadReadOnly"] = nextHeadContext.take(NEIGHBOR_CONTEXT_CHARS)
            }
            return GSON.toJson(payload)
        }

        internal fun chunkAtomsPreservingParagraphs(
            atoms: List<AiSpeechAtom>,
            maxChars: Int,
        ): List<List<AiSpeechAtom>> {
            if (atoms.isEmpty()) return emptyList()
            val byParagraph = atoms.groupBy(AiSpeechAtom::paragraphIndex).values.toList()
            val result = mutableListOf<MutableList<AiSpeechAtom>>()
            var current = mutableListOf<AiSpeechAtom>()
            var currentChars = 0
            for (paragraphAtoms in byParagraph) {
                val paragraphChars = paragraphAtoms.sumOf { it.text.length }
                if (current.isNotEmpty() && currentChars + paragraphChars > maxChars) {
                    result += current
                    current = mutableListOf()
                    currentChars = 0
                }
                current.addAll(paragraphAtoms)
                currentChars += paragraphChars
            }
            if (current.isNotEmpty()) result += current
            return result
        }

        internal fun stripThinkingBlocks(rawText: String): String {
            var text = rawText
            while (true) {
                val openIdx = text.indexOf("<think>", ignoreCase = true)
                if (openIdx < 0) break
                val closeIdx = text.indexOf("</think>", startIndex = openIdx + 7, ignoreCase = true)
                text = if (closeIdx >= 0) {
                    text.removeRange(openIdx, closeIdx + 8)
                } else {
                    // 未闭合的思考标签：尝试从首个 JSON 对象起保留，避免丢失正文 JSON
                    val jsonStart = text.indexOf('{', startIndex = openIdx + 7)
                    if (jsonStart >= 0) text.substring(jsonStart) else text.substring(0, openIdx)
                }
            }
            return text.trim()
        }

        internal fun stripCodeFences(rawText: String): String {
            val trimmed = rawText.trim()
            val fenceStart = trimmed.indexOf("```")
            if (fenceStart >= 0) {
                val afterOpen = trimmed.indexOf('\n', startIndex = fenceStart + 3)
                val bodyStart = if (afterOpen >= 0) afterOpen + 1 else fenceStart + 3
                val fenceEnd = trimmed.indexOf("```", startIndex = bodyStart)
                val inner = if (fenceEnd > bodyStart) {
                    trimmed.substring(bodyStart, fenceEnd).trim()
                } else {
                    trimmed.substring(bodyStart).trim()
                }
                if (inner.contains('{')) {
                    return inner
                }
            }
            return trimmed
        }

        internal fun stripTrailingCommas(jsonText: String): String {
            val out = StringBuilder(jsonText.length)
            var inString = false
            var escaped = false
            var i = 0
            while (i < jsonText.length) {
                val ch = jsonText[i]
                if (inString) {
                    out.append(ch)
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                    i++
                    continue
                }
                if (ch == '"') {
                    inString = true
                    out.append(ch)
                    i++
                    continue
                }
                if (ch == ',') {
                    var look = i + 1
                    while (look < jsonText.length && jsonText[look].isWhitespace()) {
                        look++
                    }
                    if (look < jsonText.length && (jsonText[look] == '}' || jsonText[look] == ']')) {
                        i++
                        continue
                    }
                }
                out.append(ch)
                i++
            }
            return out.toString()
        }

        private fun parseJsonObjectSafe(candidate: String): JsonObject? = runCatching {
            val element = JsonParser.parseString(stripTrailingCommas(candidate))
            if (element.isJsonObject) element.asJsonObject else null
        }.getOrNull()

        private fun extractFirstBalancedObject(text: String, fromIndex: Int = 0): String? {
            val start = text.indexOf('{', startIndex = fromIndex)
            if (start < 0) return null
            var depth = 0
            var inString = false
            var escaped = false
            for (i in start until text.length) {
                val ch = text[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                    continue
                }
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return text.substring(start, i + 1)
                        }
                    }
                }
            }
            return null
        }

        private fun extractArrayMemberObjects(text: String, keyName: String): List<JsonObject> {
            val keyToken = "\"$keyName\""
            val keyIdx = text.indexOf(keyToken)
            if (keyIdx < 0) return emptyList()
            val arrayStart = text.indexOf('[', startIndex = keyIdx + keyToken.length)
            if (arrayStart < 0) return emptyList()

            val objects = mutableListOf<JsonObject>()
            var inString = false
            var escaped = false
            var arrayDepth = 0
            var objDepth = 0
            var objStart = -1
            for (i in arrayStart until text.length) {
                val ch = text[i]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                    continue
                }
                when (ch) {
                    '"' -> inString = true
                    '[' -> if (objDepth == 0) arrayDepth++
                    ']' -> if (objDepth == 0) {
                        arrayDepth--
                        if (arrayDepth <= 0) break
                    }
                    '{' -> {
                        if (objDepth == 0) objStart = i
                        objDepth++
                    }
                    '}' -> if (objDepth > 0) {
                        objDepth--
                        if (objDepth == 0 && objStart >= 0) {
                            val slice = text.substring(objStart, i + 1)
                            parseJsonObjectSafe(slice)?.let { objects += it }
                            objStart = -1
                        }
                    }
                }
            }
            return objects
        }

        private fun salvageTruncatedDirectorJson(text: String): ParsedDirectorResponse? {
            val segmentObjects = extractArrayMemberObjects(text, "segments")
            if (segmentObjects.isEmpty()) return null
            val characterObjects = extractArrayMemberObjects(text, "characters")
            val characters = characterObjects.mapNotNull(::parseRawCharacter)
            val segments = segmentObjects.mapNotNull(::parseRawSegment)
            if (segments.isEmpty()) return null
            return ParsedDirectorResponse(characters = characters, segments = segments)
        }

        private fun parseRawCharacter(obj: JsonObject): RawAiCharacter? {
            val name = obj.optString("name").trim()
            if (name.isEmpty()) return null
            val aliases = obj.optStringList("aliases")
                .map { it.trim() }
                .filter(String::isNotEmpty)
                .distinct()
                .take(MAX_ALIASES)
            val rawPrompt = obj.optString("voiceDesignPrompt").ifBlank { obj.optString("voicePrompt") }
            return RawAiCharacter(
                name = name,
                aliases = aliases,
                gender = obj.optNullableString("gender"),
                age = obj.optNullableString("age"),
                isExtra = obj.optBoolean("isExtra", false),
                voiceDesignPrompt = MimoProtocolHelper.stripSpeedWords(rawPrompt).take(200),
            )
        }

        private fun parseRawSegment(obj: JsonObject): RawAiSegment? {
            val atomIds = obj.optStringList("atomIds")
                .map { it.trim() }
                .filter(String::isNotEmpty)
            if (atomIds.isEmpty()) return null
            val type = normalizeSegmentType(obj.optString("type").ifBlank { obj.optString("segmentType") })
            val speaker = obj.optString("speaker").ifBlank { obj.optString("speakerName") }.trim()
            val emotion = SpeechEmotion.fromStorage(obj.optString("emotion")).storageValue
            val rawDirector = obj.optString("director").ifBlank { obj.optString("directorInstruction") }
            val cleanDirector = MimoProtocolHelper.stripSpeedWords(rawDirector).take(120).ifBlank { null }
            val rawTags = obj.optStringList("audioTags")
            val safeTags = MimoProtocolHelper.sanitizeAudioTags(rawTags, maxTags = 2)
            return RawAiSegment(
                atomIds = atomIds,
                segmentType = type,
                speakerName = speaker,
                emotion = emotion,
                directorInstruction = cleanDirector,
                audioTags = safeTags,
            )
        }

        internal fun parseDirectorJson(rawText: String): ParsedDirectorResponse {
            val withoutThink = stripThinkingBlocks(rawText)
            val cleaned = stripCodeFences(withoutThink)
            val start = cleaned.indexOf('{')
            require(start >= 0) { "AI 导演返回内容不含有效 JSON 对象" }

            val end = cleaned.lastIndexOf('}')
            val root = (if (end > start) parseJsonObjectSafe(cleaned.substring(start, end + 1)) else null)
                ?: extractFirstBalancedObject(cleaned, start)?.let(::parseJsonObjectSafe)

            if (root == null) {
                salvageTruncatedDirectorJson(cleaned)?.let { return it }
                error("AI 导演返回内容不含有效 JSON 对象")
            }

            val characters = root.optArray("characters").mapNotNull { element ->
                element.takeIf { it.isJsonObject }?.asJsonObject?.let(::parseRawCharacter)
            }
            val segments = root.optArray("segments").mapNotNull { element ->
                element.takeIf { it.isJsonObject }?.asJsonObject?.let(::parseRawSegment)
            }
            return ParsedDirectorResponse(characters = characters, segments = segments)
        }

        /**
         * 零改写校验 + 引号内外合并拦截 + 局部漏标规则回填。
         *
         * 保证输出：
         * 1. 原文严格来自 `paragraph.text.substring(atom.start, atom.end)`（100% 零改写）；
         * 2. 任何将引号内对白与引号外提示语合并到同一 segment 的结果，强制在引号边界拆开；
         * 3. 漏标/越界/重复 atom 局部使用 [RuleBasedSpeechSegmenter] 回填，不作废整章；
         * 4. 区间严格有序、不重叠且完整覆盖本批全部 atoms。
         */
        internal fun validateAndRepairChunk(
            atoms: List<AiSpeechAtom>,
            paragraphsByIndex: Map<Int, CanonicalSpeechParagraph>,
            rawSegments: List<RawAiSegment>,
        ): List<ResolvedAtomSpan> {
            if (atoms.isEmpty()) return emptyList()
            val atomsById = atoms.associateBy(AiSpeechAtom::id)
            val atomOrder = atoms.mapIndexed { idx, atom -> atom.id to idx }.toMap()

            // 按段计算每个 atom 是否处于引号对白内，用于拦截引号内外错误合并
            val atomInQuote = hashMapOf<String, Boolean>()
            val ruleDraftsByParagraph = hashMapOf<Int, List<io.legado.app.domain.model.readaloud.SpeechSegmentDraft>>()
            atoms.groupBy(AiSpeechAtom::paragraphIndex).forEach { (paragraphIndex, pAtoms) ->
                val paragraph = paragraphsByIndex[paragraphIndex] ?: return@forEach
                computeAtomQuoteStates(paragraph.text, pAtoms).forEach { (id, quoted) ->
                    atomInQuote[id] = quoted
                }
                ruleDraftsByParagraph[paragraphIndex] = RuleBasedSpeechSegmenter.segment(
                    listOf(paragraph),
                    ContentSplitPolicy.SentenceLevel,
                )
            }

            val claimed = LinkedHashMap<String, ResolvedAtomSpan>(atoms.size)

            for (rawSeg in rawSegments) {
                val validAtoms = rawSeg.atomIds
                    .mapNotNull { id -> atomsById[id]?.takeIf { id !in claimed } }
                    .sortedBy { atomOrder.getValue(it.id) }
                if (validAtoms.isEmpty()) continue

                // 跨段合并拦截：拆回按段独立处理
                val hasMixedQuoteBoundary = validAtoms.map { atomInQuote[it.id] == true }.distinct().size > 1

                for (atom in validAtoms) {
                    val paragraph = paragraphsByIndex[atom.paragraphIndex] ?: continue
                    val start = atom.start.coerceIn(0, paragraph.text.length)
                    val end = atom.end.coerceIn(start, paragraph.text.length)
                    if (end <= start) continue
                    val canonicalText = paragraph.text.substring(start, end)
                    val quoted = atomInQuote[atom.id] == true

                    // 引号内外错误合并拦截：若同一 segment 同时包含引号内外 atom，引号外强制降为旁白，引号内保留对白/角色
                    val effectiveType: String
                    val effectiveSpeaker: String
                    val effectiveDirector: String?
                    val effectiveTags: List<String>
                    val effectiveEmotion: String

                    if (hasMixedQuoteBoundary && !quoted) {
                        effectiveType = DirectorCueAnnotation.TYPE_NARRATOR
                        effectiveSpeaker = NARRATOR_SPEAKER
                        effectiveDirector = if (rawSeg.segmentType == DirectorCueAnnotation.TYPE_NARRATOR) {
                            rawSeg.directorInstruction
                        } else {
                            null
                        }
                        effectiveTags = emptyList()
                        effectiveEmotion = ""
                    } else if (hasMixedQuoteBoundary && quoted) {
                        effectiveType = if (rawSeg.segmentType == DirectorCueAnnotation.TYPE_NARRATOR) {
                            DirectorCueAnnotation.TYPE_DIALOGUE
                        } else {
                            rawSeg.segmentType
                        }
                        effectiveSpeaker = rawSeg.speakerName.takeUnless {
                            it.isBlank() || it == NARRATOR_SPEAKER
                        } ?: ""
                        effectiveDirector = rawSeg.directorInstruction
                        effectiveTags = rawSeg.audioTags
                        effectiveEmotion = rawSeg.emotion
                    } else {
                        effectiveType = rawSeg.segmentType
                        effectiveSpeaker = if (effectiveType == DirectorCueAnnotation.TYPE_NARRATOR) {
                            NARRATOR_SPEAKER
                        } else {
                            rawSeg.speakerName
                        }
                        effectiveDirector = rawSeg.directorInstruction
                        effectiveTags = if (effectiveType == DirectorCueAnnotation.TYPE_NARRATOR) {
                            rawSeg.audioTags.take(1)
                        } else {
                            rawSeg.audioTags
                        }
                        effectiveEmotion = rawSeg.emotion
                    }

                    claimed[atom.id] = ResolvedAtomSpan(
                        paragraphIndex = atom.paragraphIndex,
                        start = start,
                        end = end,
                        chapterStart = paragraph.chapterPosition + start,
                        chapterEnd = paragraph.chapterPosition + end,
                        text = canonicalText,
                        segmentType = effectiveType,
                        speakerName = effectiveSpeaker,
                        emotion = effectiveEmotion,
                        directorInstruction = effectiveDirector,
                        audioTags = effectiveTags,
                        inQuote = quoted,
                        repairedByRule = false,
                    )
                }
            }

            // 局部漏标回填：未被 AI 覆盖的原子用规则分段器补齐，不作废整章
            val orderedSpans = ArrayList<ResolvedAtomSpan>(atoms.size)
            for (atom in atoms) {
                val existing = claimed[atom.id]
                if (existing != null) {
                    orderedSpans += existing
                    continue
                }
                val paragraph = paragraphsByIndex[atom.paragraphIndex] ?: continue
                val start = atom.start.coerceIn(0, paragraph.text.length)
                val end = atom.end.coerceIn(start, paragraph.text.length)
                if (end <= start) continue
                val canonicalText = paragraph.text.substring(start, end)
                val quoted = atomInQuote[atom.id] == true
                val ruleDraft = ruleDraftsByParagraph[atom.paragraphIndex]?.firstOrNull { draft ->
                    minOf(draft.end, end) > maxOf(draft.start, start)
                }
                val fallbackType = when (ruleDraft?.roleType) {
                    SpeechRoleType.Character -> DirectorCueAnnotation.TYPE_DIALOGUE
                    SpeechRoleType.Thought -> DirectorCueAnnotation.TYPE_THOUGHT
                    SpeechRoleType.Unknown -> DirectorCueAnnotation.TYPE_UNKNOWN
                    SpeechRoleType.Narrator -> DirectorCueAnnotation.TYPE_NARRATOR
                    null -> if (quoted) DirectorCueAnnotation.TYPE_DIALOGUE else DirectorCueAnnotation.TYPE_NARRATOR
                }
                orderedSpans += ResolvedAtomSpan(
                    paragraphIndex = atom.paragraphIndex,
                    start = start,
                    end = end,
                    chapterStart = paragraph.chapterPosition + start,
                    chapterEnd = paragraph.chapterPosition + end,
                    text = canonicalText,
                    segmentType = fallbackType,
                    speakerName = if (fallbackType == DirectorCueAnnotation.TYPE_NARRATOR) NARRATOR_SPEAKER else "",
                    emotion = ruleDraft?.emotion.orEmpty(),
                    directorInstruction = null,
                    audioTags = emptyList(),
                    inQuote = quoted,
                    repairedByRule = true,
                )
            }

            return mergeAdjacentSafeSpans(orderedSpans, paragraphsByIndex)
        }

        private fun mergeAdjacentSafeSpans(
            spans: List<ResolvedAtomSpan>,
            paragraphsByIndex: Map<Int, CanonicalSpeechParagraph>,
        ): List<ResolvedAtomSpan> {
            if (spans.size < 2) return spans
            val merged = ArrayList<ResolvedAtomSpan>(spans.size)
            for (span in spans) {
                val prev = merged.lastOrNull()
                if (prev != null &&
                    prev.paragraphIndex == span.paragraphIndex &&
                    prev.end == span.start &&
                    prev.inQuote == span.inQuote &&
                    prev.segmentType == span.segmentType &&
                    prev.speakerName == span.speakerName &&
                    prev.emotion == span.emotion &&
                    prev.directorInstruction == span.directorInstruction &&
                    prev.audioTags == span.audioTags
                ) {
                    val paragraph = paragraphsByIndex[prev.paragraphIndex]
                    val combinedText = if (paragraph != null) {
                        paragraph.text.substring(prev.start, span.end)
                    } else {
                        prev.text + span.text
                    }
                    merged[merged.lastIndex] = prev.copy(
                        end = span.end,
                        chapterEnd = span.chapterEnd,
                        text = combinedText,
                        repairedByRule = prev.repairedByRule && span.repairedByRule,
                    )
                } else {
                    merged += span
                }
            }
            return merged
        }

        /**
         * 判断段内每个原子是否属于引号内部（含开/闭引号本身）。
         * 跨原子成对引号（如一段对白含两句话被切成两个 atom）均识别为 `true`。
         */
        internal fun computeAtomQuoteStates(
            paragraphText: String,
            atoms: List<AiSpeechAtom>,
        ): Map<String, Boolean> {
            if (paragraphText.isEmpty() || atoms.isEmpty()) return emptyMap()
            val charQuoted = BooleanArray(paragraphText.length)
            var activeClose: Char? = null
            for (i in paragraphText.indices) {
                val ch = paragraphText[i]
                if (activeClose != null) {
                    charQuoted[i] = true
                    if (ch == activeClose) {
                        activeClose = null
                    }
                } else {
                    val isWordApostrophe = ch == '\'' &&
                        paragraphText.getOrNull(i - 1)?.isLetterOrDigit() == true &&
                        paragraphText.getOrNull(i + 1)?.isLetterOrDigit() == true
                    val pairClose = if (!isWordApostrophe) QUOTE_PAIRS[ch] else null
                    if (pairClose != null) {
                        charQuoted[i] = true
                        activeClose = pairClose
                    }
                }
            }
            return atoms.associate { atom ->
                val start = atom.start.coerceIn(0, paragraphText.length)
                val end = atom.end.coerceIn(start, paragraphText.length)
                var quotedChars = 0
                var nonWhitespaceChars = 0
                for (i in start until end) {
                    if (!paragraphText[i].isWhitespace()) {
                        nonWhitespaceChars++
                        if (charQuoted[i]) quotedChars++
                    }
                }
                val isQuoted = nonWhitespaceChars > 0 && quotedChars * 2 >= nonWhitespaceChars
                atom.id to isQuoted
            }
        }

        private fun normalizeSegmentType(raw: String): String {
            return when (raw.trim().lowercase()) {
                "narrator", "narration", "旁白" -> DirectorCueAnnotation.TYPE_NARRATOR
                "dialogue", "character", "speech", "对白", "台词", "角色" -> DirectorCueAnnotation.TYPE_DIALOGUE
                "thought", "inner", "monologue", "内心", "独白", "心理" -> DirectorCueAnnotation.TYPE_THOUGHT
                else -> DirectorCueAnnotation.TYPE_UNKNOWN
            }
        }

        private fun cleanSpeakerName(raw: String): String = raw.trim()
            .trim('“', '”', '‘', '’', '"', '\'', '《', '》', '【', '】')
            .take(24)

        internal fun canonicalCharacterKey(name: String): String =
            normalizeNameKey(name).ifBlank { "unknown" }

        private fun normalizeNameKey(raw: String): String = WHITESPACE_REGEX.replace(raw.trim(), "")
            .lowercase()

        private fun buildCharacterLookup(
            records: List<CharacterVoiceDesignRecord>,
        ): Map<String, CharacterVoiceDesignRecord> {
            val map = linkedMapOf<String, CharacterVoiceDesignRecord>()
            records.forEach { registerLookup(it, map) }
            return map
        }

        private fun registerLookup(
            record: CharacterVoiceDesignRecord,
            target: MutableMap<String, CharacterVoiceDesignRecord>,
        ) {
            target[record.characterKey] = record
            target[normalizeNameKey(record.characterName)] = record
            record.aliases.forEach { alias ->
                val aliasKey = normalizeNameKey(alias)
                if (aliasKey.isNotEmpty() && aliasKey !in target) {
                    target[aliasKey] = record
                }
            }
        }

        private fun lookupCharacter(
            speakerName: String,
            lookup: Map<String, CharacterVoiceDesignRecord>,
        ): CharacterVoiceDesignRecord? {
            val key = normalizeNameKey(cleanSpeakerName(speakerName))
            if (key.isEmpty()) return null
            return lookup[key]
        }

        private fun JsonObject.optArray(key: String): JsonArray =
            get(key)?.takeIf { it.isJsonArray }?.asJsonArray ?: JsonArray()

        private fun JsonObject.optStringList(key: String): List<String> {
            val element = get(key) ?: return emptyList()
            return when {
                element.isJsonArray -> element.asJsonArray.mapNotNull {
                    it.takeIf { e -> e.isJsonPrimitive }?.asString
                }
                element.isJsonPrimitive -> listOf(element.asString)
                else -> emptyList()
            }
        }

        private fun JsonObject.optString(key: String): String =
            get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

        private fun JsonObject.optNullableString(key: String): String? =
            get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() }

        private fun JsonObject.optBoolean(key: String, default: Boolean): Boolean =
            get(key)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asBoolean }.getOrDefault(default) }
                ?: default
    }
}
