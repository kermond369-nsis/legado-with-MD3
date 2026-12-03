package io.legado.app.help.readaloud.director

import com.google.gson.JsonParser
import io.legado.app.data.entities.AiModelProfile
import io.legado.app.data.entities.AiProviderProfile
import io.legado.app.data.entities.AiTaskPreset
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookCharacterEvent
import io.legado.app.data.entities.BookCharacterProfile
import io.legado.app.data.entities.BookCharacterRelation
import io.legado.app.data.entities.BookChapter
import io.legado.app.data.entities.BookKnowledgeEntry
import io.legado.app.data.entities.BookOutlineNode
import io.legado.app.data.repository.MimoDirectorRepository
import io.legado.app.data.repository.ai.applyChatReasoning
import io.legado.app.data.repository.ai.normalizeEndpointPath
import io.legado.app.data.repository.ai.resolveAnthropicCompatibleBaseUrl
import io.legado.app.data.repository.ai.resolveOpenAiCompatibleBaseUrl
import io.legado.app.data.repository.ai.resolveOpenAiCompatibleModelsUrl
import io.legado.app.domain.gateway.AiProfileGateway
import io.legado.app.domain.gateway.AiStreamEvent
import io.legado.app.domain.gateway.AiTextGateway
import io.legado.app.domain.gateway.BookKnowledgeGateway
import io.legado.app.domain.gateway.ChapterSpeechGateway
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.gateway.ReadSettingsGateway
import io.legado.app.domain.model.AiAvailableModel
import io.legado.app.domain.model.AiGenerateRequest
import io.legado.app.domain.model.AiGenerateResponse
import io.legado.app.domain.model.AiGenerationParams
import io.legado.app.domain.model.AiMessage
import io.legado.app.domain.model.AiMessageRole
import io.legado.app.domain.model.AiModelConfig
import io.legado.app.domain.model.AiModelDraft
import io.legado.app.domain.model.AiProfileDraft
import io.legado.app.domain.model.AiProtocol
import io.legado.app.domain.model.AiProviderConfig
import io.legado.app.domain.model.AiProviderDraft
import io.legado.app.domain.model.AiProviderPresets
import io.legado.app.domain.model.AiReasoningLevel
import io.legado.app.domain.model.AiTaskPresetConfig
import io.legado.app.domain.model.AiTaskType
import io.legado.app.domain.model.readaloud.BookVoiceBinding
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.ChapterSpeechAnalysis
import io.legado.app.domain.model.readaloud.ChapterSpeechSegment
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechAnalysisMode
import io.legado.app.domain.model.readaloud.SpeechResolutionSource
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.mimo.ChapterDirectorScript
import io.legado.app.domain.model.readaloud.mimo.CharacterVoiceDesignRecord
import io.legado.app.domain.model.readaloud.mimo.DirectorCueAnnotation
import io.legado.app.domain.model.readaloud.mimo.DirectorScriptReadyEvent
import io.legado.app.domain.model.readaloud.mimo.MimoDirectorEventBus
import io.legado.app.domain.model.readaloud.mimo.MimoDirectorStatus
import io.legado.app.domain.model.readaloud.mimo.VoiceDesignCandidate
import io.legado.app.domain.model.readaloud.mimo.VoiceDesignStatus
import io.legado.app.domain.model.settings.ReadSettings
import io.legado.app.domain.usecase.AnalyzeChapterSpeechUseCase
import io.legado.app.domain.usecase.BuildSpeechPlanUseCase
import io.legado.app.domain.usecase.PrepareChapterSpeechPlanUseCase
import io.legado.app.domain.usecase.RefineSpeechWithAiUseCase
import io.legado.app.domain.usecase.ResolveLocalSpeakersUseCase
import io.legado.app.help.readaloud.mimo.MimoVoiceDesignClient
import io.legado.app.help.readaloud.segment.AiSpeechAtomizer
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class MimoDirectorUseCaseTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `zero rewrite validation preserves exact text, strips fences and filters tags and speed words`() {
        val paragraph = CanonicalSpeechParagraph(
            index = 0,
            text = "夜雨滂沱。沈清秋轻声道：“别回头，直接往前走。”",
            chapterPosition = 100,
        )
        val atoms = AiSpeechAtomizer.atomize(paragraph)
        val rawAiJson = """
            ```json
            {
              "characters": [
                {
                  "name": "沈清秋",
                  "aliases": ["清秋", "师尊"],
                  "gender": "male",
                  "age": "young_adult",
                  "isExtra": false,
                  "voiceDesignPrompt": "温润清冷的青年男声，语速放慢一点，声线清亮克制。"
                }
              ],
              "segments": [
                {
                  "atomIds": ["${atoms[0].id}", "${atoms[1].id}"],
                  "type": "narrator",
                  "speaker": "旁白",
                  "emotion": "calm",
                  "director": "",
                  "audioTags": []
                },
                {
                  "atomIds": ["${atoms[2].id}"],
                  "type": "dialogue",
                  "speaker": "沈清秋",
                  "emotion": "whispering",
                  "director": "压低声音安抚，语速加快，带一丝关切",
                  "audioTags": ["[轻笑]", "[非法标签]", "叹气", "[耳语]"]
                }
              ]
            }
            ```
        """.trimIndent()

        val parsed = MimoChapterDirectorUseCase.parseDirectorJson(rawAiJson)
        assertEquals(1, parsed.characters.size)
        assertFalse(parsed.characters.first().voiceDesignPrompt.contains("语速"))

        val resolved = MimoChapterDirectorUseCase.validateAndRepairChunk(
            atoms = atoms,
            paragraphsByIndex = mapOf(0 to paragraph),
            rawSegments = parsed.segments,
        )

        assertEquals(paragraph.text, resolved.joinToString("") { it.text })
        assertEquals(2, resolved.size)
        assertEquals(DirectorCueAnnotation.TYPE_NARRATOR, resolved[0].segmentType)
        assertNull(resolved[0].directorInstruction)
        assertEquals(100, resolved[0].chapterStart)
        assertEquals(DirectorCueAnnotation.TYPE_DIALOGUE, resolved[1].segmentType)
        assertEquals("沈清秋", resolved[1].speakerName)
        assertFalse(resolved[1].directorInstruction.orEmpty().contains("语速"))
        assertEquals(listOf("[轻笑]", "[叹气]"), resolved[1].audioTags)
        assertEquals(100 + paragraph.text.length, resolved.last().chapterEnd)
    }

    @Test
    fun `quote boundary merge interceptor splits narration tag from quoted dialogue`() {
        val paragraph = CanonicalSpeechParagraph(
            index = 0,
            text = "张三冷笑道：“你以为逃得掉吗？”他迈步上前。",
            chapterPosition = 20,
        )
        val atoms = AiSpeechAtomizer.atomize(paragraph)
        assertTrue(atoms.size >= 3)

        // 模拟 AI 错误地将引号外提示语、引号内对白、引号外动作合并进了同一个 segment
        val badMerged = MimoChapterDirectorUseCase.RawAiSegment(
            atomIds = atoms.map { it.id },
            segmentType = DirectorCueAnnotation.TYPE_DIALOGUE,
            speakerName = "张三",
            emotion = "angry",
            directorInstruction = "语气冰冷带嘲讽",
            audioTags = listOf("[轻笑]"),
        )

        val resolved = MimoChapterDirectorUseCase.validateAndRepairChunk(
            atoms = atoms,
            paragraphsByIndex = mapOf(0 to paragraph),
            rawSegments = listOf(badMerged),
        )

        assertEquals(paragraph.text, resolved.joinToString("") { it.text })
        assertEquals(3, resolved.size)

        assertEquals("张三冷笑道：", resolved[0].text)
        assertEquals(DirectorCueAnnotation.TYPE_NARRATOR, resolved[0].segmentType)
        assertEquals("旁白", resolved[0].speakerName)
        assertTrue(resolved[0].audioTags.isEmpty())

        assertEquals("“你以为逃得掉吗？”", resolved[1].text)
        assertEquals(DirectorCueAnnotation.TYPE_DIALOGUE, resolved[1].segmentType)
        assertEquals("张三", resolved[1].speakerName)
        assertEquals("语气冰冷带嘲讽", resolved[1].directorInstruction)
        assertEquals(listOf("[轻笑]"), resolved[1].audioTags)

        assertEquals("他迈步上前。", resolved[2].text)
        assertEquals(DirectorCueAnnotation.TYPE_NARRATOR, resolved[2].segmentType)
    }

    @Test
    fun `partial omission and unknown atom ids are repaired locally by rule without failing chapter`() {
        val p0 = CanonicalSpeechParagraph(0, "风声呼啸。“快进来！”李四挥手喊道。", 0)
        val atoms = AiSpeechAtomizer.atomize(p0)
        assertTrue(atoms.size >= 3)

        // AI 漏掉了第一个和最后一个 atom，且夹带了不存在的 atomId 与重复 atomId
        val partialAi = listOf(
            MimoChapterDirectorUseCase.RawAiSegment(
                atomIds = listOf("p99:0:5", atoms[1].id, atoms[1].id),
                segmentType = DirectorCueAnnotation.TYPE_DIALOGUE,
                speakerName = "李四",
                emotion = "surprised",
                directorInstruction = "焦急呼喊",
                audioTags = emptyList(),
            ),
        )

        val resolved = MimoChapterDirectorUseCase.validateAndRepairChunk(
            atoms = atoms,
            paragraphsByIndex = mapOf(0 to p0),
            rawSegments = partialAi,
        )

        assertEquals(p0.text, resolved.joinToString("") { it.text })
        assertTrue(resolved.zipWithNext().all { (a, b) -> a.chapterEnd == b.chapterStart })
        val dialogue = resolved.first { it.text.contains("快进来") }
        assertEquals("李四", dialogue.speakerName)
        assertFalse(dialogue.repairedByRule)
        assertTrue(resolved.first().repairedByRule)
        assertTrue(resolved.last().repairedByRule)
    }

    @Test
    fun `sidecar repository persists scripts and characters atomically and matches cue spans`() = runBlocking {
        val dir = tempFolder.newFolder("sidecar")
        val bookUrl = "https://example.invalid/book/1001"
        val repo1 = MimoDirectorRepository(dir)

        val script = ChapterDirectorScript(
            bookUrl = bookUrl,
            chapterIndex = 2,
            contentHash = "hash-ch2",
            annotations = listOf(
                DirectorCueAnnotation(0, 10, "旁白", DirectorCueAnnotation.TYPE_NARRATOR, null, emptyList()),
                DirectorCueAnnotation(10, 26, "林婉", DirectorCueAnnotation.TYPE_DIALOGUE, "轻柔克制", listOf("[轻笑]")),
            ),
            generatedAtMs = 123456L,
            modelId = AiProviderPresets.DEFAULT_MIMO_FAST_MODEL,
        )
        repo1.saveChapterScript(script)

        val character = CharacterVoiceDesignRecord(
            bookUrl = bookUrl,
            characterKey = "林婉",
            characterName = "林婉",
            aliases = listOf("婉儿"),
            gender = "female",
            age = "young_adult",
            isExtra = false,
            dialogueCount = 5,
            voiceDesignPrompt = "清润柔和的青年女声。",
            status = VoiceDesignStatus.CANDIDATES_READY,
            candidates = listOf(
                VoiceDesignCandidate("cand1", "/tmp/c1.mp3", 4300L, 28_000L, 1000L),
            ),
        )
        repo1.upsertCharacter(character)

        // 新建仓储实例验证从磁盘冷读恢复（零 legado.db 依赖）
        val repo2 = MimoDirectorRepository(dir)
        val restoredScript = repo2.getChapterScript(bookUrl, 2)
        assertEquals(script, restoredScript)

        // 精确命中 / 子切片包含命中 / 零宽章标题返回 null
        assertEquals("林婉", repo2.findAnnotationForCue(bookUrl, 2, 10, 26)?.speakerName)
        assertEquals("林婉", repo2.findAnnotationForCue(bookUrl, 2, 12, 20)?.speakerName)
        assertNull(repo2.findAnnotationForCue(bookUrl, 2, 0, 0))

        val restoredCharacters = repo2.getBookCharacters(bookUrl)
        assertEquals(1, restoredCharacters.size)
        assertEquals("林婉", restoredCharacters.first().characterName)
        assertEquals(VoiceDesignStatus.CANDIDATES_READY, restoredCharacters.first().status)

        repo2.deleteBookData(bookUrl)
        assertNull(repo2.getChapterScript(bookUrl, 2))
        assertTrue(repo2.getBookCharacters(bookUrl).isEmpty())
    }

    @Test
    fun `extra threshold and custom voice cap prevent voiceclone explosion`() {
        val base = CharacterVoiceDesignRecord(
            bookUrl = "book://1",
            characterKey = "role",
            characterName = "核心角色",
            isExtra = false,
            dialogueCount = 3,
            status = VoiceDesignStatus.UNASSIGNED,
            userLocked = false,
        )
        assertTrue(MimoRoleVoiceDesignUseCase.isEligibleForAutoVoiceDesign(base, currentLockedCustomCount = 0))
        assertTrue(MimoRoleVoiceDesignUseCase.isEligibleForAutoVoiceDesign(base, currentLockedCustomCount = 17))
        // 龙套绝不自动造音色
        assertFalse(MimoRoleVoiceDesignUseCase.isEligibleForAutoVoiceDesign(base.copy(isExtra = true), 0))
        // 台词数 < 3 不自动造音色
        assertFalse(MimoRoleVoiceDesignUseCase.isEligibleForAutoVoiceDesign(base.copy(dialogueCount = 2), 0))
        // 单书自定义音色数达到 18 上限时防爆炸
        assertFalse(MimoRoleVoiceDesignUseCase.isEligibleForAutoVoiceDesign(base, currentLockedCustomCount = 18))
        // 已手动锁定或正在抽卡不重复触发
        assertFalse(MimoRoleVoiceDesignUseCase.isEligibleForAutoVoiceDesign(base.copy(userLocked = true), 0))
        assertFalse(MimoRoleVoiceDesignUseCase.isEligibleForAutoVoiceDesign(base.copy(status = VoiceDesignStatus.DESIGNING), 0))
        assertFalse(MimoRoleVoiceDesignUseCase.isEligibleForAutoVoiceDesign(base.copy(status = VoiceDesignStatus.LOCKED), 0))
    }

    @Test
    fun `lockCandidate registers mimo_clone voice and locked binding into pipeline A`() = runBlocking {
        val dir = tempFolder.newFolder("voice-lock")
        val directorRepo = MimoDirectorRepository(File(dir, "director"))
        val voiceGateway = FakeReadAloudVoiceGateway()
        val knowledgeGateway = FakeBookKnowledgeGateway()
        val engineGateway = FakeCloudTtsEngineGateway(
            listOf(
                CloudTtsEngine(
                    id = "mimo-engine-1",
                    name = "MiMo",
                    provider = CloudTtsProviderType.Mimo,
                    apiKey = "tp-fake-token-plan-test-key",
                    model = "mimo-v2.5-tts",
                    enabled = true,
                ),
            ),
        )
        val designClient = MimoVoiceDesignClient(
            filesDirProvider = { File(dir, "files") },
            httpClient = OkHttpClient(),
        )
        val useCase = MimoRoleVoiceDesignUseCase(
            directorGateway = directorRepo,
            cloudTtsEngineGateway = engineGateway,
            voiceGateway = voiceGateway,
            bookKnowledgeGateway = knowledgeGateway,
            voiceDesignClient = designClient,
        )

        val bookUrl = "book://clone-test"
        val savedCand = designClient.saveCandidateMp3(
            bookUrl = bookUrl,
            characterKey = "沈清秋",
            candidateId = "candA",
            mp3Bytes = syntheticMp3Bytes(frameCount = 160),
        )
        directorRepo.upsertCharacter(
            CharacterVoiceDesignRecord(
                bookUrl = bookUrl,
                characterKey = "沈清秋",
                characterName = "沈清秋",
                gender = "male",
                age = "young_adult",
                isExtra = false,
                dialogueCount = 4,
                voiceDesignPrompt = "清冷温润的青年男声。",
                status = VoiceDesignStatus.CANDIDATES_READY,
                candidates = listOf(
                    VoiceDesignCandidate("candA", savedCand.filePath, savedCand.durationMs, savedCand.fileBytes),
                ),
            ),
        )

        val locked = useCase.lockCandidate(bookUrl, "沈清秋", "candA", userLocked = true).getOrThrow()
        assertEquals(VoiceDesignStatus.LOCKED, locked.status)
        assertTrue(locked.userLocked)
        assertNotNull(locked.lockedSamplePath)
        assertTrue(File(locked.lockedSamplePath!!).isFile)
        assertNotNull(locked.lockedVoiceId)
        assertNotNull(locked.profileId)

        val voice = voiceGateway.getVoice(locked.lockedVoiceId!!)
        assertNotNull(voice)
        assertEquals(ReadAloudVoice.ENGINE_CLOUD, voice!!.engineType)
        assertEquals(MimoRoleVoiceDesignUseCase.MANAGED_BY_MIMO_CLONE, voice.managedBy)
        assertTrue(voice.speakerId.startsWith("clone:"))
        val config = GSON.fromJson(voice.traitsJson, CloudTtsVoiceConfig::class.java)
        assertEquals(CloudTtsVoiceConfig.MIMO_MODE_VOICE_CLONE, config.mimoMode)
        assertEquals(locked.lockedSamplePath, config.referenceAudioPath)
        assertEquals(locked.lockedSampleSha256, config.referenceAudioSha256)

        val binding = voiceGateway.getBinding(bookUrl, BookVoiceBinding.SUBJECT_CHARACTER, locked.profileId!!)
        assertNotNull(binding)
        assertTrue(binding!!.locked)
        assertEquals(voice.id, binding.voiceId)

        // 测试重置回预置音色
        val reset = useCase.resetToPreset(bookUrl, "沈清秋").getOrThrow()
        assertEquals(VoiceDesignStatus.FALLBACK_PRESET, reset.status)
        assertNull(reset.lockedSamplePath)
        assertNull(voiceGateway.getVoice(voice.id))
    }

    @Test
    fun `chapter director borrows MiMo TTS key with mimo-v2_6-flash OFF thinking and syncs pipeline A`() = runBlocking {
        val dir = tempFolder.newFolder("director-e2e")
        val directorRepo = MimoDirectorRepository(File(dir, "director"))
        val speechGateway = FakeChapterSpeechGateway()
        val knowledgeGateway = FakeBookKnowledgeGateway()
        val voiceGateway = FakeReadAloudVoiceGateway()
        val engineGateway = FakeCloudTtsEngineGateway(
            listOf(
                CloudTtsEngine(
                    id = "mimo-tts-1",
                    name = "MiMo",
                    provider = CloudTtsProviderType.Mimo,
                    baseUrl = "https://api.xiaomimimo.com/v1",
                    apiKey = "tp-fake-token-plan-test-key",
                    model = "mimo-v2.5-tts",
                    enabled = true,
                ),
            ),
        )
        val p0 = CanonicalSpeechParagraph(0, "门吱呀一声开了。苏晴笑道：“你终于回来了。”", 0)
        val atoms = AiSpeechAtomizer.atomize(p0)

        val capturedRequests = mutableListOf<AiGenerateRequest>()
        val fakeAiText = FakeAiTextGateway { request ->
            capturedRequests += request
            val responseJson = """
                {
                  "characters": [
                    {
                      "name": "苏晴",
                      "aliases": ["晴姐"],
                      "gender": "female",
                      "age": "young_adult",
                      "isExtra": false,
                      "voiceDesignPrompt": "明快柔和的青年女声，尾音微扬。"
                    }
                  ],
                  "segments": [
                    {"atomIds": ["${atoms[0].id}", "${atoms[1].id}"], "type": "narrator", "speaker": "旁白", "emotion": "calm", "director": "", "audioTags": []},
                    {"atomIds": ["${atoms[2].id}"], "type": "dialogue", "speaker": "苏晴", "emotion": "cheerful", "director": "带着笑意轻松打招呼", "audioTags": ["[轻笑]"]}
                  ]
                }
            """.trimIndent()
            Result.success(AiGenerateResponse(text = responseJson))
        }

        val roleUseCase = MimoRoleVoiceDesignUseCase(
            directorGateway = directorRepo,
            cloudTtsEngineGateway = engineGateway,
            voiceGateway = voiceGateway,
            bookKnowledgeGateway = knowledgeGateway,
            voiceDesignClient = MimoVoiceDesignClient({ File(dir, "files") }, OkHttpClient()),
        )
        val directorUseCase = MimoChapterDirectorUseCase(
            directorGateway = directorRepo,
            aiProfileGateway = EmptyAiProfileGateway(),
            aiTextGateway = fakeAiText,
            cloudTtsEngineGateway = engineGateway,
            chapterSpeechGateway = speechGateway,
            bookKnowledgeGateway = knowledgeGateway,
            readSettingsGateway = FakeReadSettingsGateway(),
            roleVoiceDesignUseCase = roleUseCase,
            bookCastMemoryProvider = { null },
            chapterListProvider = { emptyList() },
            chapterLoader = { _, _, _ -> null },
            autoDesignScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        val events = mutableListOf<DirectorScriptReadyEvent>()
        val collector = launch(Dispatchers.Unconfined) {
            events += MimoDirectorEventBus.events.first()
        }

        val script = directorUseCase.analyzeParagraphs(
            bookUrl = "book://e2e",
            chapterIndex = 0,
            chapterTitle = "第一章",
            paragraphs = listOf(p0),
            splitPolicy = ContentSplitPolicies.Paragraph,
            triggerAutoVoiceDesign = false,
        ).getOrThrow()
        collector.join()

        // 验证借用 MiMo 云 TTS Key 且默认走 mimo-v2.6-flash + Token Plan 端点 + OFF thinking + 显式 maxOutputTokens/超时
        assertEquals(1, capturedRequests.size)
        val req = capturedRequests.single()
        assertEquals(AiProviderPresets.DEFAULT_MIMO_FAST_MODEL, req.model.modelId)
        assertEquals("https://token-plan-cn.xiaomimimo.com/v1", req.model.provider.baseUrl)
        assertEquals(AiReasoningLevel.OFF, req.params.reasoningLevel)
        assertEquals(MimoChapterDirectorUseCase.LLM_MAX_OUTPUT_TOKENS, req.params.maxOutputTokens)
        assertEquals(MimoChapterDirectorUseCase.LLM_TIMEOUT_MS, req.timeoutMillis)

        // 验证事件总线与管线 A 同步
        assertEquals(1, events.size)
        assertEquals("book://e2e", events.single().bookUrl)
        assertEquals(script.contentHash, events.single().contentHash)

        // 验证 PrepareChapterSpeechPlanUseCase 在 allowBlockingAi = false 下直接命中已写入的 AI 片段，不阻塞调用 AI
        val preparePlan = PrepareChapterSpeechPlanUseCase(
            analyzeChapterSpeech = AnalyzeChapterSpeechUseCase(speechGateway),
            resolveLocalSpeakers = ResolveLocalSpeakersUseCase(knowledgeGateway, speechGateway),
            refineSpeechWithAi = RefineSpeechWithAiUseCase(
                aiProfileGateway = EmptyAiProfileGateway(),
                aiTextGateway = FakeAiTextGateway { error("allowBlockingAi=false must never call blocking AI") },
                bookKnowledgeGateway = knowledgeGateway,
                chapterSpeechGateway = speechGateway,
            ),
            buildSpeechPlan = BuildSpeechPlanUseCase(voiceGateway),
        )
        val plan = preparePlan(
            bookUrl = "book://e2e",
            chapterIndex = 0,
            paragraphs = listOf(p0),
            analysisMode = SpeechAnalysisMode.AiUnderstanding,
            policy = ContentSplitPolicies.Paragraph,
            allowBlockingAi = false,
        )
        assertEquals(2, plan.size)
        assertEquals(SpeechRoleType.Narrator, plan[0].segment.roleType)
        assertEquals(SpeechRoleType.Character, plan[1].segment.roleType)
        assertEquals("苏晴", plan[1].segment.characterName)
        assertEquals(SpeechResolutionSource.Ai, plan[1].segment.source)
    }

    @Test
    fun `AiReasoningRequest writes MiMo thinking disabled and OpenAiChatHandler routes tp keys`() {
        val scenarios = listOf(
            Triple("xiaomi_mimo", "https://custom.proxy.invalid/v1", "custom-model"),
            Triple("custom", "https://token-plan-cn.xiaomimimo.com/v1", "custom-model"),
            Triple("custom", "https://proxy.invalid/v1", "mimo-v2.6-flash"),
            Triple("custom", "https://proxy.invalid/v1", "Xiaomi/mimo-v2.6-pro"),
        )
        for ((providerId, url, modelId) in scenarios) {
            val request = AiGenerateRequest(
                model = AiModelConfig(
                    id = "m1",
                    provider = AiProviderConfig(
                        id = providerId,
                        name = providerId,
                        protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS,
                        baseUrl = url,
                        apiKey = "tp-fake-test-key",
                    ),
                    displayName = modelId,
                    modelId = modelId,
                ),
                messages = listOf(AiMessage(AiMessageRole.USER, "hello")),
                params = AiGenerationParams(reasoningLevel = AiReasoningLevel.OFF),
            )
            val body = mutableMapOf<String, Any?>("model" to modelId)
            body.applyChatReasoning(request)
            val json = JsonParser.parseString(GSON.toJson(body)).asJsonObject
            assertEquals("disabled", json.getAsJsonObject("thinking")?.get("type")?.asString)
            assertFalse(json.has("reasoning_effort"))
        }

        // AUTO 不强制发送 thinking，MEDIUM 发送 enabled
        val mediumReq = AiGenerateRequest(
            model = AiModelConfig(
                id = "m2",
                provider = AiProviderConfig("xiaomi_mimo", "MiMo", AiProtocol.OPENAI_CHAT_COMPLETIONS, "https://api.xiaomimimo.com/v1", "sk-fake"),
                displayName = "MiMo",
                modelId = "mimo-v2.6-flash",
            ),
            messages = listOf(AiMessage(AiMessageRole.USER, "hi")),
            params = AiGenerationParams(reasoningLevel = AiReasoningLevel.MEDIUM),
        )
        val mediumBody = mutableMapOf<String, Any?>()
        mediumBody.applyChatReasoning(mediumReq)
        assertEquals(mapOf("type" to "enabled"), mediumBody["thinking"])

        val autoBody = mutableMapOf<String, Any?>()
        autoBody.applyChatReasoning(mediumReq.copy(params = AiGenerationParams(reasoningLevel = AiReasoningLevel.AUTO)))
        assertFalse(autoBody.containsKey("thinking"))

        // OpenAiChatHandler & AnthropicHandler Token Plan 自动路由与末尾斜杠归一化校验
        assertEquals(
            "https://token-plan-cn.xiaomimimo.com/v1",
            resolveOpenAiCompatibleBaseUrl("https://api.xiaomimimo.com/v1/", "tp-fake-token"),
        )
        assertEquals(
            "https://token-plan-cn.xiaomimimo.com/v1",
            resolveOpenAiCompatibleBaseUrl("https://api.xiaomimimo.com/v1/chat/completions", "ttp-fake-token"),
        )
        assertEquals(
            "https://token-plan-cn.xiaomimimo.com/v1",
            resolveOpenAiCompatibleBaseUrl("https://token-plan-cn.xiaomimimo.com/v1/", "tp-fake-token"),
        )
        assertEquals(
            "https://api.xiaomimimo.com/v1",
            resolveOpenAiCompatibleBaseUrl("https://token-plan-cn.xiaomimimo.com/v1/", "sk-fake-payg"),
        )
        assertEquals(
            "https://token-plan-cn.xiaomimimo.com/v1/models",
            resolveOpenAiCompatibleModelsUrl("https://api.xiaomimimo.com/v1/models", "tp-fake-token"),
        )
        assertEquals(
            "https://api.xiaomimimo.com/v1",
            resolveOpenAiCompatibleBaseUrl("https://api.xiaomimimo.com/v1", "sk-fake-payg"),
        )
        assertEquals(
            "https://api.openai.com/v1",
            resolveOpenAiCompatibleBaseUrl("https://api.openai.com/v1/", "tp-fake-token"),
        )
        assertEquals("/chat/completions", normalizeEndpointPath("chat/completions", "/chat/completions"))
        assertEquals(
            "https://token-plan-cn.xiaomimimo.com/anthropic",
            resolveAnthropicCompatibleBaseUrl("https://api.xiaomimimo.com/anthropic/", "tp-fake-token"),
        )
        assertEquals(
            "https://api.xiaomimimo.com/anthropic",
            resolveAnthropicCompatibleBaseUrl("https://token-plan-cn.xiaomimimo.com/anthropic/", "sk-fake-payg"),
        )

        // AiProviderPresets 校验
        val mimoPreset = AiProviderPresets.items.first { it.id == "xiaomi_mimo" }
        assertEquals("mimo-v2.6-flash", mimoPreset.modelId)
        val presetIds = mimoPreset.presetModels.map { it.id }
        assertTrue("mimo-v2.6-flash" in presetIds)
        assertTrue("mimo-v2.6-pro" in presetIds)
    }

    @Test
    fun `background scheduler triggers pre-analysis only at 55 percent and never for uncached chapters`() = runBlocking {
        val dir = tempFolder.newFolder("scheduler")
        val directorRepo = MimoDirectorRepository(File(dir, "director"))
        val speechGateway = FakeChapterSpeechGateway()
        val knowledgeGateway = FakeBookKnowledgeGateway()
        val voiceGateway = FakeReadAloudVoiceGateway()
        val engineGateway = FakeCloudTtsEngineGateway(
            listOf(
                CloudTtsEngine(
                    id = "mimo-1",
                    name = "MiMo",
                    provider = CloudTtsProviderType.Mimo,
                    apiKey = "tp-fake-key",
                    enabled = true,
                ),
            ),
        )
        val analyzedChapters = java.util.Collections.synchronizedList(mutableListOf<Int>())
        val pNext = CanonicalSpeechParagraph(0, "下一章开始了。", 0)
        val atomsNext = AiSpeechAtomizer.atomize(pNext)
        val fakeAiText = FakeAiTextGateway {
            Result.success(
                AiGenerateResponse(
                    """{"characters":[],"segments":[{"atomIds":["${atomsNext[0].id}"],"type":"narrator","speaker":"旁白","emotion":"calm","director":"","audioTags":[]}]}""",
                ),
            )
        }
        val roleUseCase = MimoRoleVoiceDesignUseCase(
            directorRepo, engineGateway, voiceGateway, knowledgeGateway,
            MimoVoiceDesignClient({ File(dir, "files") }, OkHttpClient()),
        )
        val directorUseCase = MimoChapterDirectorUseCase(
            directorGateway = directorRepo,
            aiProfileGateway = EmptyAiProfileGateway(),
            aiTextGateway = fakeAiText,
            cloudTtsEngineGateway = engineGateway,
            chapterSpeechGateway = speechGateway,
            bookKnowledgeGateway = knowledgeGateway,
            readSettingsGateway = FakeReadSettingsGateway(),
            roleVoiceDesignUseCase = roleUseCase,
            bookCastMemoryProvider = { null },
            chapterListProvider = { emptyList() },
            chapterLoader = { _, chapter, _ ->
                analyzedChapters += chapter.index
                MimoChapterDirectorUseCase.LoadedChapterContext(chapter.title, listOf(pNext))
            },
            autoDesignScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        var nextIsCached = false
        val schedulerJob = SupervisorJob()
        val scheduler = MimoBackgroundDirectorScheduler(
            chapterDirectorUseCase = directorUseCase,
            directorGateway = directorRepo,
            cloudTtsEngineGateway = engineGateway,
            chapterProvider = { bookUrl, index ->
                BookChapter(url = "ch-$index", title = "第${index + 1}章", bookUrl = bookUrl, index = index)
            },
            hasCachedContent = { _, _ -> nextIsCached },
            scope = CoroutineScope(schedulerJob + Dispatchers.Unconfined),
        )
        suspend fun awaitScheduledJobs() {
            withTimeout(5_000L) {
                schedulerJob.children.toList().forEach { it.join() }
            }
        }
        val book = Book(bookUrl = "book://sched", name = "测试书")

        try {
            // 50% 不触发
            scheduler.onChapterProgress(book, 0, 0.50f)
            awaitScheduledJobs()
            assertTrue(analyzedChapters.isEmpty())

            // 60% 但下一章未缓存：严禁触发抓章或分析
            scheduler.onChapterProgress(book, 0, 0.60f)
            awaitScheduledJobs()
            assertTrue(analyzedChapters.isEmpty())

            // 下一章已缓存后到达 55%：触发且仅触发一次
            nextIsCached = true
            scheduler.onChapterProgress(book, 0, 0.55f)
            scheduler.onChapterProgress(book, 0, 0.75f)
            awaitScheduledJobs()
            assertEquals(listOf(1), analyzedChapters.toList())
            assertNotNull(directorRepo.getChapterScript(book.bookUrl, 1))
        } finally {
            schedulerJob.cancel()
        }
    }

    @Test
    fun `cancelling generateCandidates rolls back DESIGNING status via NonCancellable and rethrows`() = runBlocking {
        val dir = tempFolder.newFolder("cancel-design")
        val directorRepo = MimoDirectorRepository(File(dir, "director"))
        val bookUrl = "book://cancel-design"
        directorRepo.upsertCharacter(
            CharacterVoiceDesignRecord(
                bookUrl = bookUrl,
                characterKey = "林婉",
                characterName = "林婉",
                gender = "female",
                age = "young_adult",
                voiceDesignPrompt = "清润柔和的青年女声。",
                status = VoiceDesignStatus.UNASSIGNED,
            ),
        )

        val requestArrived = CompletableDeferred<Unit>()
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val serverThread = thread(isDaemon = true) {
            runCatching {
                server.accept().use { socket ->
                    requestArrived.complete(Unit)
                    // 保持连接挂起直到客户端取消并断开
                    socket.getInputStream().read()
                }
            }
        }
        try {
            val engineGateway = FakeCloudTtsEngineGateway(
                listOf(
                    CloudTtsEngine(
                        id = "mimo-loopback",
                        name = "MiMo",
                        provider = CloudTtsProviderType.Mimo,
                        baseUrl = "http://127.0.0.1:${server.localPort}/v1",
                        apiKey = "test-fake-loopback-key",
                        model = "mimo-v2.5-tts",
                        enabled = true,
                    ),
                ),
            )
            val useCase = MimoRoleVoiceDesignUseCase(
                directorGateway = directorRepo,
                cloudTtsEngineGateway = engineGateway,
                voiceGateway = FakeReadAloudVoiceGateway(),
                bookKnowledgeGateway = FakeBookKnowledgeGateway(),
                voiceDesignClient = MimoVoiceDesignClient({ File(dir, "files") }, OkHttpClient()),
            )

            var rethrownCancellation = false
            var returnedFailureResult = false
            val job = launch(Dispatchers.IO) {
                try {
                    useCase.generateCandidates(bookUrl, "林婉", count = 1)
                    returnedFailureResult = true
                } catch (_: CancellationException) {
                    rethrownCancellation = true
                    throw CancellationException("propagated")
                }
            }

            withTimeout(5_000L) { requestArrived.await() }
            assertEquals(VoiceDesignStatus.DESIGNING, directorRepo.getCharacter(bookUrl, "林婉")?.status)

            job.cancelAndJoin()
            assertTrue(rethrownCancellation)
            assertFalse(returnedFailureResult)
            assertEquals(VoiceDesignStatus.UNASSIGNED, directorRepo.getCharacter(bookUrl, "林婉")?.status)
        } finally {
            runCatching { server.close() }
            serverThread.join(1_000L)
        }
    }

    @Test
    fun `cancelling chapter director propagates CancellationException without writing Error status`() = runBlocking {
        val dir = tempFolder.newFolder("cancel-director")
        val directorRepo = MimoDirectorRepository(File(dir, "director"))
        val speechGateway = FakeChapterSpeechGateway()
        val knowledgeGateway = FakeBookKnowledgeGateway()
        val voiceGateway = FakeReadAloudVoiceGateway()
        val engineGateway = FakeCloudTtsEngineGateway(
            listOf(
                CloudTtsEngine(
                    id = "mimo-cancel",
                    name = "MiMo",
                    provider = CloudTtsProviderType.Mimo,
                    apiKey = "tp-fake-cancel-key",
                    enabled = true,
                ),
            ),
        )
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val fakeAiText = FakeAiTextGateway {
            started.complete(Unit)
            gate.await()
            Result.success(AiGenerateResponse("{}"))
        }
        val roleUseCase = MimoRoleVoiceDesignUseCase(
            directorRepo, engineGateway, voiceGateway, knowledgeGateway,
            MimoVoiceDesignClient({ File(dir, "files") }, OkHttpClient()),
        )
        val directorUseCase = MimoChapterDirectorUseCase(
            directorGateway = directorRepo,
            aiProfileGateway = EmptyAiProfileGateway(),
            aiTextGateway = fakeAiText,
            cloudTtsEngineGateway = engineGateway,
            chapterSpeechGateway = speechGateway,
            bookKnowledgeGateway = knowledgeGateway,
            readSettingsGateway = FakeReadSettingsGateway(),
            roleVoiceDesignUseCase = roleUseCase,
            bookCastMemoryProvider = { null },
            chapterListProvider = { emptyList() },
            chapterLoader = { _, _, _ -> null },
            autoDesignScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        val p0 = CanonicalSpeechParagraph(0, "夜色渐沉。", 0)
        val book = Book(bookUrl = "book://cancel-dir", name = "取消测试")
        val chapter = BookChapter(url = "ch-0", title = "第一章", bookUrl = book.bookUrl, index = 0)

        var propagated = false
        val directJob = launch(Dispatchers.Default) {
            try {
                directorUseCase.analyzeParagraphs(
                    bookUrl = book.bookUrl,
                    chapterIndex = 0,
                    chapterTitle = chapter.title,
                    paragraphs = listOf(p0),
                    triggerAutoVoiceDesign = false,
                )
            } catch (_: CancellationException) {
                propagated = true
                throw CancellationException("propagated")
            }
        }
        withTimeout(5_000L) { started.await() }
        directJob.cancelAndJoin()
        assertTrue(propagated)

        val started2 = CompletableDeferred<Unit>()
        val schedulerDirector = MimoChapterDirectorUseCase(
            directorGateway = directorRepo,
            aiProfileGateway = EmptyAiProfileGateway(),
            aiTextGateway = FakeAiTextGateway {
                started2.complete(Unit)
                gate.await()
                Result.success(AiGenerateResponse("{}"))
            },
            cloudTtsEngineGateway = engineGateway,
            chapterSpeechGateway = speechGateway,
            bookKnowledgeGateway = knowledgeGateway,
            readSettingsGateway = FakeReadSettingsGateway(),
            roleVoiceDesignUseCase = roleUseCase,
            bookCastMemoryProvider = { null },
            chapterListProvider = { emptyList() },
            chapterLoader = { _, _, _ -> null },
            autoDesignScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )
        val schedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scheduler = MimoBackgroundDirectorScheduler(
            chapterDirectorUseCase = schedulerDirector,
            directorGateway = directorRepo,
            cloudTtsEngineGateway = engineGateway,
            chapterProvider = { _, _ -> null },
            hasCachedContent = { _, _ -> false },
            scope = schedScope,
        )
        scheduler.scheduleCurrentChapter(book, chapter, paragraphs = listOf(p0))
        withTimeout(5_000L) { started2.await() }
        scheduler.cancelBook(book.bookUrl)
        schedScope.coroutineContext[Job]?.children?.toList()?.forEach { it.join() }
        assertEquals(MimoDirectorStatus.Idle, scheduler.observeStatus().value)
    }

    @Test
    fun `parseDirectorJson recovers from think tags trailing commas string atomIds and truncated tail`() {
        val withThinkAndTrailingComma = """
            <think>
            分析对话结构，注意 {"fake": 1} 不应干扰 JSON 提取。
            </think>
            ```json
            {
              "characters": [
                {"name": "林墨", "aliases": "墨哥", "gender": "male", "age": "young_adult", "isExtra": false, "voiceDesignPrompt": "沉稳男声",},
              ],
              "segments": [
                {"atomIds": "p0:0:5", "type": "dialogue", "speaker": "林墨", "emotion": "calm", "director": "低声说，", "audioTags": "[叹气]",},
              ],
            }
            ```
        """.trimIndent()
        val parsed = MimoChapterDirectorUseCase.parseDirectorJson(withThinkAndTrailingComma)
        assertEquals(1, parsed.characters.size)
        assertEquals(listOf("墨哥"), parsed.characters.first().aliases)
        assertEquals(1, parsed.segments.size)
        assertEquals(listOf("p0:0:5"), parsed.segments.first().atomIds)
        assertEquals(listOf("[叹气]"), parsed.segments.first().audioTags)

        // 模拟输出触达 max_tokens 被截断在最后一条 segment 中间
        val truncated = """
            {
              "characters": [{"name": "苏晴", "aliases": [], "gender": "female", "age": "young_adult", "isExtra": false, "voiceDesignPrompt": "清甜女声"}],
              "segments": [
                {"atomIds": ["p0:0:6"], "type": "narrator", "speaker": "旁白", "emotion": "calm", "director": "", "audioTags": []},
                {"atomIds": ["p0:6:12"], "type": "dialogue", "speaker": "苏晴", "emotion": "cheerful", "director": "笑意盈盈", "audioTags": ["[轻笑]"]},
                {"atomIds": ["p1:0:8"], "type": "dial
        """.trimIndent()
        val salvaged = MimoChapterDirectorUseCase.parseDirectorJson(truncated)
        assertEquals(1, salvaged.characters.size)
        assertEquals(2, salvaged.segments.size)
        assertEquals("苏晴", salvaged.segments[1].speakerName)
    }

    @Test
    fun `broken primary CHAT preset falls back to active preferred MiMo TTS engine without failing chapter`() = runBlocking {
        val dir = tempFolder.newFolder("director-fallback")
        val directorRepo = MimoDirectorRepository(File(dir, "director"))
        val speechGateway = FakeChapterSpeechGateway()
        val knowledgeGateway = FakeBookKnowledgeGateway()
        val voiceGateway = FakeReadAloudVoiceGateway()
        val engineGateway = FakeCloudTtsEngineGateway(
            listOf(
                CloudTtsEngine(
                    id = "mimo-old",
                    name = "Old MiMo",
                    provider = CloudTtsProviderType.Mimo,
                    apiKey = "sk-fake-old-payg-key",
                    enabled = true,
                ),
                CloudTtsEngine(
                    id = "mimo-active",
                    name = "Active MiMo",
                    provider = CloudTtsProviderType.Mimo,
                    apiKey = "tp-fake-active-token-plan",
                    enabled = true,
                ),
            ),
        )
        val brokenChatProfile = object : AiProfileGateway by EmptyAiProfileGateway() {
            override suspend fun getTaskPreset(taskType: String): AiTaskPresetConfig? {
                if (taskType != AiTaskType.CHAT) return null
                return AiTaskPresetConfig(
                    id = "chat-broken",
                    taskType = AiTaskType.CHAT,
                    name = "Broken Chat",
                    model = AiModelConfig(
                        id = "broken-chat-model",
                        provider = AiProviderConfig(
                            id = "broken_openai",
                            name = "Broken",
                            protocol = AiProtocol.OPENAI_CHAT_COMPLETIONS,
                            baseUrl = "https://broken.invalid/v1",
                            apiKey = "sk-expired-chat-key",
                        ),
                        displayName = "Broken",
                        modelId = "gpt-expired",
                    ),
                    promptTemplate = "",
                )
            }
        }
        val p0 = CanonicalSpeechParagraph(0, "门开了。“你好。”", 0)
        val atoms = AiSpeechAtomizer.atomize(p0)
        val calledModels = mutableListOf<Pair<String, String>>()
        val fakeAiText = FakeAiTextGateway { req ->
            calledModels += req.model.modelId to req.model.provider.apiKey
            if (req.model.modelId == "gpt-expired") {
                Result.failure(IllegalStateException("HTTP 401: invalid api-key: sk-expired-chat-key"))
            } else {
                Result.success(
                    AiGenerateResponse(
                        """{"characters":[],"segments":[{"atomIds":["${atoms[0].id}"],"type":"narrator","speaker":"旁白","emotion":"calm","director":"","audioTags":[]},{"atomIds":["${atoms[1].id}"],"type":"dialogue","speaker":"林风","emotion":"calm","director":"","audioTags":[]}]}""",
                    ),
                )
            }
        }
        val roleUseCase = MimoRoleVoiceDesignUseCase(
            directorRepo, engineGateway, voiceGateway, knowledgeGateway,
            MimoVoiceDesignClient({ File(dir, "files") }, OkHttpClient()),
        )
        val directorUseCase = MimoChapterDirectorUseCase(
            directorGateway = directorRepo,
            aiProfileGateway = brokenChatProfile,
            aiTextGateway = fakeAiText,
            cloudTtsEngineGateway = engineGateway,
            chapterSpeechGateway = speechGateway,
            bookKnowledgeGateway = knowledgeGateway,
            readSettingsGateway = FakeReadSettingsGateway(),
            roleVoiceDesignUseCase = roleUseCase,
            bookCastMemoryProvider = { null },
            chapterListProvider = { emptyList() },
            chapterLoader = { _, _, _ -> null },
            autoDesignScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        val script = directorUseCase.analyzeParagraphs(
            bookUrl = "book://fallback",
            chapterIndex = 0,
            chapterTitle = "第一章",
            paragraphs = listOf(p0),
            triggerAutoVoiceDesign = false,
            preferredMimoEngineId = "mimo-active",
        ).getOrThrow()

        assertEquals(2, calledModels.size)
        assertEquals("gpt-expired" to "sk-expired-chat-key", calledModels[0])
        assertEquals(AiProviderPresets.DEFAULT_MIMO_FAST_MODEL to "tp-fake-active-token-plan", calledModels[1])
        assertEquals(AiProviderPresets.DEFAULT_MIMO_FAST_MODEL, script.modelId)
    }

    @Test
    fun `background scheduler never crashes on failure or unexpected exception and sanitizes Error status`() = runBlocking {
        val dir = tempFolder.newFolder("sched-error")
        val directorRepo = MimoDirectorRepository(File(dir, "director"))
        val speechGateway = FakeChapterSpeechGateway()
        val knowledgeGateway = FakeBookKnowledgeGateway()
        val voiceGateway = FakeReadAloudVoiceGateway()
        val engineGateway = FakeCloudTtsEngineGateway(
            listOf(
                CloudTtsEngine(
                    id = "mimo-1",
                    name = "MiMo",
                    provider = CloudTtsProviderType.Mimo,
                    apiKey = "tp-fake-secret-999999",
                    enabled = true,
                ),
            ),
        )
        val failingAi = FakeAiTextGateway {
            Result.failure(
                IllegalStateException(
                    "HTTP 403: api-key: tp-fake-secret-999999 Authorization: Bearer sk-leaked888888",
                ),
            )
        }
        val roleUseCase = MimoRoleVoiceDesignUseCase(
            directorRepo, engineGateway, voiceGateway, knowledgeGateway,
            MimoVoiceDesignClient({ File(dir, "files") }, OkHttpClient()),
        )
        val directorUseCase = MimoChapterDirectorUseCase(
            directorGateway = directorRepo,
            aiProfileGateway = EmptyAiProfileGateway(),
            aiTextGateway = failingAi,
            cloudTtsEngineGateway = engineGateway,
            chapterSpeechGateway = speechGateway,
            bookKnowledgeGateway = knowledgeGateway,
            readSettingsGateway = FakeReadSettingsGateway(),
            roleVoiceDesignUseCase = roleUseCase,
            bookCastMemoryProvider = { null },
            chapterListProvider = { emptyList() },
            chapterLoader = { _, _, _ -> null },
            autoDesignScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        )

        val schedJob = SupervisorJob()
        val scheduler = MimoBackgroundDirectorScheduler(
            chapterDirectorUseCase = directorUseCase,
            directorGateway = directorRepo,
            cloudTtsEngineGateway = engineGateway,
            chapterProvider = { _, _ -> null },
            hasCachedContent = { _, _ -> false },
            scope = CoroutineScope(schedJob + Dispatchers.Unconfined),
        )
        val book = Book(bookUrl = "book://err", name = "异常测试")
        val chapter = BookChapter(url = "ch-0", title = "第一章", bookUrl = book.bookUrl, index = 0)
        val p0 = CanonicalSpeechParagraph(0, "夜色渐沉。", 0)

        try {
            scheduler.scheduleCurrentChapter(book, chapter, paragraphs = listOf(p0), preferredEngineId = "mimo-1")
            schedJob.children.toList().forEach { it.join() }

            val status = scheduler.observeStatus().value
            assertTrue("Expected MimoDirectorStatus.Error but got $status", status is MimoDirectorStatus.Error)
            val errStatus = status as MimoDirectorStatus.Error
            assertFalse(errStatus.message.contains("tp-fake-secret-999999"))
            assertFalse(errStatus.message.contains("sk-leaked888888"))
            assertTrue(errStatus.message.contains("HTTP 403"))
        } finally {
            schedJob.cancel()
        }

        // 同时验证前置检查抛异常（如网关崩溃）也不崩溃主线程/协程作用域
        val throwingEngineGateway = object : CloudTtsEngineGateway by engineGateway {
            override suspend fun get(id: String): CloudTtsEngine? = error("db locked api_key=tp-hidden123456")
        }
        val schedJob2 = SupervisorJob()
        val resilientScheduler = MimoBackgroundDirectorScheduler(
            chapterDirectorUseCase = directorUseCase,
            directorGateway = directorRepo,
            cloudTtsEngineGateway = throwingEngineGateway,
            chapterProvider = { _, _ -> null },
            hasCachedContent = { _, _ -> false },
            scope = CoroutineScope(schedJob2 + Dispatchers.Unconfined),
        )
        try {
            resilientScheduler.scheduleCurrentChapter(book, chapter, paragraphs = listOf(p0), preferredEngineId = "mimo-1")
            schedJob2.children.toList().forEach { it.join() }

            val status = resilientScheduler.observeStatus().value
            assertTrue(status is MimoDirectorStatus.Error)
            val errStatus = status as MimoDirectorStatus.Error
            assertFalse(errStatus.message.contains("tp-hidden123456"))
            assertTrue(errStatus.message.contains("db locked"))
        } finally {
            schedJob2.cancel()
        }
    }

    private fun syntheticMp3Bytes(frameCount: Int): ByteArray {
        // MPEG1 Layer III, 128kbps, 44.1kHz, mono -> frameSize = 417 bytes, 1152 samples/frame
        val frameSize = 417
        val out = ByteArrayOutputStream(frameCount * frameSize)
        val frame = ByteArray(frameSize)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xFB.toByte()
        frame[2] = 0x90.toByte()
        frame[3] = 0xC0.toByte()
        repeat(frameCount) { out.write(frame) }
        return out.toByteArray()
    }
}

private class FakeAiTextGateway(
    private val onGenerate: suspend (AiGenerateRequest) -> Result<AiGenerateResponse>,
) : AiTextGateway {
    override suspend fun generate(request: AiGenerateRequest): Result<AiGenerateResponse> = onGenerate(request)
    override fun generateStream(request: AiGenerateRequest): Flow<AiStreamEvent> = emptyFlow()
    override suspend fun fetchModels(provider: AiProviderConfig): Result<List<AiAvailableModel>> =
        Result.success(emptyList())
}

private class EmptyAiProfileGateway : AiProfileGateway {
    override fun observeProviders(): Flow<List<AiProviderProfile>> = emptyFlow()
    override fun observeModels(): Flow<List<AiModelProfile>> = emptyFlow()
    override fun observePresets(): Flow<List<AiTaskPreset>> = emptyFlow()
    override suspend fun getProvider(id: String): AiProviderProfile? = null
    override suspend fun getModel(id: String): AiModelProfile? = null
    override suspend fun getModelConfig(id: String): AiModelConfig? = null
    override suspend fun getTaskPreset(taskType: String): AiTaskPresetConfig? = null
    override suspend fun getProviderApiKey(providerId: String): String = ""
    override suspend fun saveProvider(draft: AiProviderDraft): AiProviderProfile = error("unused")
    override suspend fun saveModel(draft: AiModelDraft): AiModelProfile = error("unused")
    override suspend fun importProviderModels(providerId: String, models: List<AiAvailableModel>): List<AiModelProfile> = emptyList()
    override suspend fun setDefaultModel(modelProfileId: String): AiTaskPresetConfig = error("unused")
    override suspend fun saveDefaultChatProfile(draft: AiProfileDraft): AiTaskPresetConfig = error("unused")
    override suspend fun saveTaskPreset(taskType: String, promptTemplate: String, temperature: Float, maxOutputTokens: Int): AiTaskPresetConfig = error("unused")
    override suspend fun deleteProvider(providerId: String) = Unit
    override suspend fun deleteModel(modelId: String) = Unit
}

private class FakeCloudTtsEngineGateway(
    initial: List<CloudTtsEngine> = emptyList(),
) : CloudTtsEngineGateway {
    private val store = linkedMapOf<String, CloudTtsEngine>().apply {
        initial.forEach { put(it.id, it) }
    }
    override fun observeAll(): Flow<List<CloudTtsEngine>> = MutableStateFlow(store.values.toList())
    override suspend fun getAll(): List<CloudTtsEngine> = store.values.toList()
    override suspend fun get(id: String): CloudTtsEngine? = store[id]
    override suspend fun upsert(engine: CloudTtsEngine) { store[engine.id] = engine }
    override suspend fun delete(engine: CloudTtsEngine) { store.remove(engine.id) }
}

private class FakeReadAloudVoiceGateway : ReadAloudVoiceGateway {
    private val voices = linkedMapOf<String, ReadAloudVoice>()
    private val bindings = linkedMapOf<Triple<String, String, String>, BookVoiceBinding>()

    override suspend fun <T> withTransaction(block: suspend () -> T): T = block()
    override suspend fun countExcludedVoices(): Int = voices.values.count { it.excluded }
    override fun observeVoices(): Flow<List<ReadAloudVoice>> = MutableStateFlow(voices.values.toList())
    override suspend fun getVoices(): List<ReadAloudVoice> = voices.values.toList()
    override suspend fun getEnabledVoices(): List<ReadAloudVoice> = voices.values.filter { it.enabled && it.available }
    override suspend fun getVoice(id: String): ReadAloudVoice? = voices[id]
    override suspend fun upsertVoice(voice: ReadAloudVoice) { voices[voice.id] = voice }
    override suspend fun deleteVoice(voice: ReadAloudVoice) { voices.remove(voice.id) }
    override fun observeBindings(bookUrl: String): Flow<List<BookVoiceBinding>> =
        MutableStateFlow(bindings.values.filter { it.bookUrl == bookUrl })
    override suspend fun getBindings(bookUrl: String): List<BookVoiceBinding> =
        bindings.values.filter { it.bookUrl == bookUrl }
    override suspend fun getBinding(bookUrl: String, subjectType: String, subjectId: String): BookVoiceBinding? =
        bindings[Triple(bookUrl, subjectType, subjectId)]
    override suspend fun upsertBinding(binding: BookVoiceBinding) {
        bindings[Triple(binding.bookUrl, binding.subjectType, binding.subjectId)] = binding
    }
    override suspend fun deleteBinding(binding: BookVoiceBinding) {
        bindings.remove(Triple(binding.bookUrl, binding.subjectType, binding.subjectId))
    }
}

private class FakeBookKnowledgeGateway : BookKnowledgeGateway {
    private val profiles = linkedMapOf<String, BookCharacterProfile>()
    override suspend fun searchCharacterProfiles(bookUrl: String, query: String, limit: Int): List<BookCharacterProfile> =
        profiles.values.filter { it.bookUrl == bookUrl && query in it.name }.take(limit)
    override suspend fun getCharacterProfiles(bookUrl: String, limit: Int): List<BookCharacterProfile> =
        profiles.values.filter { it.bookUrl == bookUrl }.take(limit)
    override suspend fun getCharacterProfile(bookUrl: String, idOrName: String): BookCharacterProfile? =
        profiles.values.firstOrNull { it.bookUrl == bookUrl && (it.id == idOrName || it.name == idOrName) }
    override suspend fun getCharacterEvents(bookUrl: String, characterId: String?, maxChapterIndex: Int?, limit: Int): List<BookCharacterEvent> = emptyList()
    override suspend fun getCharacterRelations(bookUrl: String, characterId: String, limit: Int): List<BookCharacterRelation> = emptyList()
    override suspend fun getBookCharacterRelations(bookUrl: String, limit: Int): List<BookCharacterRelation> = emptyList()
    override suspend fun searchKnowledgeEntries(bookUrl: String, query: String, type: String?, chapterIndex: Int?, limit: Int): List<BookKnowledgeEntry> = emptyList()
    override suspend fun getOutlineNodes(bookUrl: String, chapterIndex: Int?, nodeType: String?, limit: Int): List<BookOutlineNode> = emptyList()
    override suspend fun upsertCharacterProfile(profile: BookCharacterProfile) { profiles[profile.id] = profile }
    override suspend fun upsertCharacterEvent(event: BookCharacterEvent) = Unit
    override suspend fun upsertCharacterRelation(relation: BookCharacterRelation) = Unit
    override suspend fun upsertKnowledgeEntry(entry: BookKnowledgeEntry) = Unit
    override suspend fun upsertOutlineNode(node: BookOutlineNode) = Unit
    override suspend fun deleteCharacterProfile(bookUrl: String, characterId: String, deleteRelations: Boolean, deleteEvents: Boolean) {
        profiles.remove(characterId)
    }
    override suspend fun deleteCharacterRelation(relationId: String) = Unit
    override suspend fun deleteKnowledgeEntry(entryId: String) = Unit
}

private class FakeChapterSpeechGateway : ChapterSpeechGateway {
    private val analyses = linkedMapOf<String, ChapterSpeechAnalysis>()
    private val segments = linkedMapOf<String, List<ChapterSpeechSegment>>()

    override suspend fun getAnalysis(
        bookUrl: String,
        chapterIndex: Int,
        contentHash: String,
        resolverVersion: String,
    ): ChapterSpeechAnalysis? = analyses.values.firstOrNull {
        it.bookUrl == bookUrl &&
            it.chapterIndex == chapterIndex &&
            it.contentHash == contentHash &&
            it.resolverVersion == resolverVersion
    }

    override suspend fun upsertAnalysis(analysis: ChapterSpeechAnalysis) {
        analyses[analysis.id] = analysis
    }

    override suspend fun saveAnalysis(
        analysis: ChapterSpeechAnalysis,
        segments: List<ChapterSpeechSegment>,
    ) {
        analyses[analysis.id] = analysis
        this.segments[analysis.id] = segments
    }

    override suspend fun getSegments(analysisId: String): List<ChapterSpeechSegment> =
        segments[analysisId].orEmpty()

    override suspend fun replaceSegments(analysisId: String, segments: List<ChapterSpeechSegment>) {
        this.segments[analysisId] = segments
    }

    override suspend fun deleteChapter(bookUrl: String, chapterIndex: Int) {
        val ids = analyses.values.filter { it.bookUrl == bookUrl && it.chapterIndex == chapterIndex }.map { it.id }
        ids.forEach {
            analyses.remove(it)
            segments.remove(it)
        }
    }
}

private class FakeReadSettingsGateway : ReadSettingsGateway {
    private val state = MutableStateFlow(ReadSettings())
    override val currentSettings: ReadSettings get() = state.value
    override val settings: Flow<ReadSettings> = state
    override suspend fun update(transform: (ReadSettings) -> ReadSettings) {
        state.value = transform(state.value)
    }
}
