package io.legado.app.feature.readaloud.mimo

import android.media.AudioAttributes
import android.media.MediaPlayer
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import io.legado.app.data.repository.BookRepository
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.MimoDirectorGateway
import io.legado.app.domain.gateway.ReadAloudVoiceGateway
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.mimo.CharacterVoiceDesignRecord
import io.legado.app.domain.model.readaloud.mimo.MimoDirectorStatus
import io.legado.app.domain.model.readaloud.mimo.VoiceDesignStatus
import io.legado.app.help.readaloud.director.MimoBackgroundDirectorScheduler
import io.legado.app.help.readaloud.director.MimoChapterDirectorUseCase
import io.legado.app.help.readaloud.director.MimoRoleVoiceDesignUseCase
import io.legado.app.help.readaloud.mimo.ErrorSanitizer
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toPersistentSet
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal interface LocalAudioPreviewPlayer {
    fun play(
        filePath: String,
        onCompleted: () -> Unit,
        onError: (String) -> Unit,
    )

    fun stop()
    fun release()
}

internal class AndroidMediaPlayerPreviewPlayer : LocalAudioPreviewPlayer {
    private var mediaPlayer: MediaPlayer? = null
    private var playGeneration: Long = 0L

    override fun play(
        filePath: String,
        onCompleted: () -> Unit,
        onError: (String) -> Unit,
    ) {
        stop()
        val generation = ++playGeneration
        runCatching {
            val player = mediaPlayer ?: MediaPlayer().also { mediaPlayer = it }
            player.reset()
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            player.setDataSource(filePath)
            player.setOnCompletionListener {
                if (generation == playGeneration) onCompleted()
            }
            player.setOnErrorListener { _, what, extra ->
                if (generation == playGeneration) {
                    onError("音频试听失败 ($what/$extra)")
                }
                true
            }
            player.setOnPreparedListener { prepared ->
                if (generation == playGeneration) {
                    runCatching { prepared.start() }.onFailure { error ->
                        stop()
                        onError(ErrorSanitizer.sanitize(error.localizedMessage).ifBlank { "音频试听失败" })
                    }
                }
            }
            player.prepareAsync()
        }.onFailure { error ->
            stop()
            onError(ErrorSanitizer.sanitize(error.localizedMessage).ifBlank { "音频试听失败" })
        }
    }

    override fun stop() {
        playGeneration++
        runCatching {
            mediaPlayer?.let { player ->
                player.setOnPreparedListener(null)
                player.setOnCompletionListener(null)
                player.setOnErrorListener(null)
                if (player.isPlaying) {
                    player.stop()
                }
                player.reset()
            }
        }
    }

    override fun release() {
        playGeneration++
        runCatching { mediaPlayer?.release() }
        mediaPlayer = null
    }
}

class MimoVoiceStudioViewModel internal constructor(
    private val bookUrl: String,
    private val directorGateway: MimoDirectorGateway,
    private val roleVoiceDesignUseCase: MimoRoleVoiceDesignUseCase,
    private val chapterDirectorUseCase: MimoChapterDirectorUseCase,
    private val backgroundDirectorScheduler: MimoBackgroundDirectorScheduler,
    private val cloudTtsEngineGateway: CloudTtsEngineGateway,
    private val voiceGateway: ReadAloudVoiceGateway,
    private val bookRepository: BookRepository,
    private val audioPlayer: LocalAudioPreviewPlayer,
) : ViewModel() {

    constructor(
        bookUrl: String,
        directorGateway: MimoDirectorGateway,
        roleVoiceDesignUseCase: MimoRoleVoiceDesignUseCase,
        chapterDirectorUseCase: MimoChapterDirectorUseCase,
        backgroundDirectorScheduler: MimoBackgroundDirectorScheduler,
        cloudTtsEngineGateway: CloudTtsEngineGateway,
        voiceGateway: ReadAloudVoiceGateway,
        bookRepository: BookRepository,
    ) : this(
        bookUrl = bookUrl,
        directorGateway = directorGateway,
        roleVoiceDesignUseCase = roleVoiceDesignUseCase,
        chapterDirectorUseCase = chapterDirectorUseCase,
        backgroundDirectorScheduler = backgroundDirectorScheduler,
        cloudTtsEngineGateway = cloudTtsEngineGateway,
        voiceGateway = voiceGateway,
        bookRepository = bookRepository,
        audioPlayer = AndroidMediaPlayerPreviewPlayer(),
    )

    private val _uiState = MutableStateFlow(MimoVoiceStudioUiState(bookUrl = bookUrl))
    val uiState = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<MimoVoiceStudioEffect>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    private val lockedCandidateIdByRole = ConcurrentHashMap<String, String>()
    private var scriptObserveJob: Job? = null

    init {
        observeStaticStreams()
        loadBookContext()
    }

    fun onIntent(intent: MimoVoiceStudioIntent) {
        when (intent) {
            MimoVoiceStudioIntent.Refresh -> loadBookContext()
            MimoVoiceStudioIntent.ScanOpeningChapters -> scanOpeningChapters()
            MimoVoiceStudioIntent.DirectCurrentChapter -> directCurrentChapter()
            is MimoVoiceStudioIntent.ToggleExpandCharacter -> toggleExpandCharacter(intent.characterKey)
            MimoVoiceStudioIntent.ToggleExtrasSection -> {
                _uiState.update { it.copy(extrasExpanded = !it.extrasExpanded) }
            }
            is MimoVoiceStudioIntent.SaveVoicePrompt -> {
                saveVoicePrompt(intent.characterKey, intent.prompt)
            }
            is MimoVoiceStudioIntent.DrawCandidates -> {
                drawCandidates(intent.characterKey, intent.promptOverride, intent.count)
            }
            is MimoVoiceStudioIntent.TogglePlayCandidate -> {
                togglePlayCandidate(intent.candidateId, intent.filePath)
            }
            MimoVoiceStudioIntent.StopPlayback -> stopPlayback()
            is MimoVoiceStudioIntent.LockCandidate -> {
                lockCandidate(intent.characterKey, intent.candidateId)
            }
            is MimoVoiceStudioIntent.ResetToPreset -> resetToPreset(intent.characterKey)
            is MimoVoiceStudioIntent.PromoteExtraToCustomVoice -> {
                promoteExtraToCustomVoice(intent.characterKey)
            }
        }
    }

    private fun observeStaticStreams() {
        viewModelScope.launch {
            combine(
                directorGateway.observeBookCharacters(bookUrl),
                cloudTtsEngineGateway.observeAll(),
                voiceGateway.observeVoices(),
                backgroundDirectorScheduler.observeStatus(),
            ) { records, engines, voices, rawStatus ->
                StudioObservedSnapshot(
                    records = records,
                    mimoEngineName = engines.firstOrNull {
                        it.provider == CloudTtsProviderType.Mimo &&
                            it.enabled &&
                            it.apiKey.isNotBlank()
                    }?.name.orEmpty(),
                    availableVoiceIds = voices
                        .filter { it.enabled && it.available }
                        .mapTo(HashSet()) { it.id },
                    directorStatus = filterStatusForBook(rawStatus, bookUrl),
                )
            }.collect { snapshot ->
                val sorted = snapshot.records.sortedWith(
                    compareBy<CharacterVoiceDesignRecord> { statusSortRank(it.status) }
                        .thenByDescending { it.dialogueCount }
                        .thenBy { it.characterName }
                )
                val mapped = sorted.map { record ->
                    toRoleCardUi(
                        record = record,
                        availableVoiceIds = snapshot.availableVoiceIds,
                        lockedCandidateId = lockedCandidateIdByRole[record.characterKey],
                    )
                }
                val (extras, cores) = mapped.partition { it.isExtra }
                _uiState.update { state ->
                    state.copy(
                        isLoading = false,
                        hasMimoEngine = snapshot.mimoEngineName.isNotBlank(),
                        mimoEngineName = snapshot.mimoEngineName,
                        directorStatus = snapshot.directorStatus,
                        coreCharacters = cores.toImmutableList(),
                        extraCharacters = extras.toImmutableList(),
                    )
                }
            }
        }
    }

    private fun loadBookContext() {
        viewModelScope.launch {
            try {
                val book = bookRepository.getBook(bookUrl)
                val chapterIndex = book?.durChapterIndex?.coerceAtLeast(0) ?: 0
                val chapter = bookRepository.getChapter(bookUrl, chapterIndex)
                val chapterTitle = chapter?.title?.takeIf { it.isNotBlank() }
                    ?: book?.durChapterTitle.orEmpty()
                _uiState.update { state ->
                    state.copy(
                        bookName = book?.name.orEmpty(),
                        currentChapterIndex = chapterIndex,
                        currentChapterTitle = chapterTitle,
                    )
                }
                observeChapterScript(chapterIndex)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                emitToast(ErrorSanitizer.sanitize(error.localizedMessage).ifBlank { "加载书籍信息失败" })
            }
        }
    }

    private fun observeChapterScript(chapterIndex: Int) {
        scriptObserveJob?.cancel()
        scriptObserveJob = viewModelScope.launch {
            directorGateway.observeChapterScript(bookUrl, chapterIndex).collect { script ->
                _uiState.update { state ->
                    state.copy(currentChapterAnnotationCount = script?.annotations?.size ?: 0)
                }
            }
        }
    }

    private fun toggleExpandCharacter(characterKey: String) {
        _uiState.update { state ->
            val next = if (state.expandedCharacterKey == characterKey) null else characterKey
            state.copy(expandedCharacterKey = next)
        }
    }

    private fun scanOpeningChapters() {
        if (_uiState.value.scanningOpeningChapters) return
        viewModelScope.launch {
            _uiState.update { it.copy(scanningOpeningChapters = true) }
            try {
                val book = bookRepository.getBook(bookUrl)
                if (book == null) {
                    emitToast("未找到当前书籍记录")
                    return@launch
                }
                chapterDirectorUseCase.scanOpeningChapters(
                    book = book,
                    maxChapters = DEFAULT_OPENING_SCAN_CHAPTERS,
                ).onSuccess { result ->
                    when {
                        result.scannedChapters == 0 && result.skippedUncachedChapters > 0 -> {
                            emitToast("前 3 章正文尚未缓存，请先打开阅读或缓存后再扫描（不会自动联网抓章）")
                        }
                        result.scannedChapters == 0 && result.errors.isNotEmpty() -> {
                            emitToast("扫描失败：${ErrorSanitizer.sanitize(result.errors.first(), 160)}")
                        }
                        else -> {
                            emitToast(
                                "已扫描 ${result.scannedChapters} 章，当前共发现 ${result.discoveredCharacters} 个角色"
                            )
                        }
                    }
                }.onFailure { error ->
                    emitToast("扫描角色失败：${ErrorSanitizer.sanitize(error.message, 160)}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                _uiState.update { it.copy(scanningOpeningChapters = false) }
            }
        }
    }

    private fun directCurrentChapter() {
        if (_uiState.value.directingCurrentChapter) return
        viewModelScope.launch {
            _uiState.update { it.copy(directingCurrentChapter = true) }
            try {
                val book = bookRepository.getBook(bookUrl)
                if (book == null) {
                    emitToast("未找到当前书籍记录")
                    return@launch
                }
                val chapterIndex = _uiState.value.currentChapterIndex
                chapterDirectorUseCase.analyzeChapterByIndex(
                    book = book,
                    chapterIndex = chapterIndex,
                    forceReanalyze = true,
                ).onSuccess { script ->
                    emitToast(
                        "第 ${script.chapterIndex + 1} 章导演剧本已生成（${script.annotations.size} 条标注）"
                    )
                }.onFailure { error ->
                    emitToast("生成导演剧本失败：${ErrorSanitizer.sanitize(error.message, 160)}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                _uiState.update { it.copy(directingCurrentChapter = false) }
            }
        }
    }

    private fun saveVoicePrompt(characterKey: String, prompt: String) {
        viewModelScope.launch {
            addBusyCharacter(characterKey)
            try {
                roleVoiceDesignUseCase.updateVoicePrompt(
                    bookUrl = bookUrl,
                    characterKey = characterKey,
                    voiceDesignPrompt = prompt,
                ).onSuccess {
                    emitToast("已保存音色白描（语速词已自动过滤）")
                }.onFailure { error ->
                    emitToast("保存失败：${ErrorSanitizer.sanitize(error.message, 160)}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                removeBusyCharacter(characterKey)
            }
        }
    }

    private fun drawCandidates(
        characterKey: String,
        promptOverride: String?,
        count: Int,
    ) {
        if (characterKey in _uiState.value.designingCharacterKeys) return
        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    designingCharacterKeys = (state.designingCharacterKeys + characterKey)
                        .toPersistentSet()
                )
            }
            try {
                roleVoiceDesignUseCase.generateCandidates(
                    bookUrl = bookUrl,
                    characterKey = characterKey,
                    promptOverride = promptOverride,
                    count = count,
                ).onSuccess { record ->
                    emitToast("「${record.characterName}」抽卡完成，共 ${record.candidates.size} 条候选可试听")
                }.onFailure { error ->
                    emitToast("抽卡失败：${ErrorSanitizer.sanitize(error.message, 160)}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                _uiState.update { state ->
                    state.copy(
                        designingCharacterKeys = (state.designingCharacterKeys - characterKey)
                            .toPersistentSet()
                    )
                }
            }
        }
    }

    private fun togglePlayCandidate(candidateId: String, filePath: String) {
        if (_uiState.value.playingCandidateId == candidateId) {
            stopPlayback()
            return
        }
        val file = File(filePath)
        if (!file.isFile || file.length() <= 0L) {
            stopPlayback()
            emitToast("音频样本不存在，请重新抽卡生成")
            return
        }
        _uiState.update { it.copy(playingCandidateId = candidateId) }
        audioPlayer.play(
            filePath = file.absolutePath,
            onCompleted = {
                _uiState.update { state ->
                    if (state.playingCandidateId == candidateId) {
                        state.copy(playingCandidateId = null)
                    } else {
                        state
                    }
                }
            },
            onError = { message ->
                _uiState.update { state ->
                    if (state.playingCandidateId == candidateId) {
                        state.copy(playingCandidateId = null)
                    } else {
                        state
                    }
                }
                emitToast(message)
            },
        )
    }

    private fun stopPlayback() {
        audioPlayer.stop()
        _uiState.update { it.copy(playingCandidateId = null) }
    }

    private fun lockCandidate(characterKey: String, candidateId: String) {
        viewModelScope.launch {
            addBusyCharacter(characterKey)
            try {
                roleVoiceDesignUseCase.lockCandidate(
                    bookUrl = bookUrl,
                    characterKey = characterKey,
                    candidateId = candidateId,
                    userLocked = true,
                ).onSuccess { record ->
                    lockedCandidateIdByRole[characterKey] = candidateId
                    emitToast("已锁定「${record.characterName}」的专属 voiceclone 音色")
                }.onFailure { error ->
                    emitToast("锁定音色失败：${ErrorSanitizer.sanitize(error.message, 160)}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                removeBusyCharacter(characterKey)
            }
        }
    }

    private fun resetToPreset(characterKey: String) {
        viewModelScope.launch {
            addBusyCharacter(characterKey)
            try {
                if (_uiState.value.playingCandidateId == "locked:$characterKey") {
                    stopPlayback()
                }
                roleVoiceDesignUseCase.resetToPreset(
                    bookUrl = bookUrl,
                    characterKey = characterKey,
                ).onSuccess { record ->
                    lockedCandidateIdByRole.remove(characterKey)
                    emitToast("「${record.characterName}」已重置回预置音色")
                }.onFailure { error ->
                    emitToast("重置失败：${ErrorSanitizer.sanitize(error.message, 160)}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                removeBusyCharacter(characterKey)
            }
        }
    }

    private fun promoteExtraToCustomVoice(characterKey: String) {
        viewModelScope.launch {
            addBusyCharacter(characterKey)
            try {
                roleVoiceDesignUseCase.promoteExtraToCustomVoice(
                    bookUrl = bookUrl,
                    characterKey = characterKey,
                ).onSuccess { record ->
                    _uiState.update { it.copy(expandedCharacterKey = characterKey) }
                    emitToast("「${record.characterName}」已晋升为核心角色，可点击抽卡生成专属音色")
                }.onFailure { error ->
                    emitToast("晋升失败：${ErrorSanitizer.sanitize(error.message, 160)}")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } finally {
                removeBusyCharacter(characterKey)
            }
        }
    }

    private fun addBusyCharacter(characterKey: String) {
        _uiState.update { state ->
            state.copy(busyCharacterKeys = (state.busyCharacterKeys + characterKey).toPersistentSet())
        }
    }

    private fun removeBusyCharacter(characterKey: String) {
        _uiState.update { state ->
            state.copy(busyCharacterKeys = (state.busyCharacterKeys - characterKey).toPersistentSet())
        }
    }

    private fun emitToast(message: String) {
        _effects.tryEmit(MimoVoiceStudioEffect.ShowToast(message))
    }

    override fun onCleared() {
        scriptObserveJob?.cancel()
        audioPlayer.release()
        super.onCleared()
    }

    private data class StudioObservedSnapshot(
        val records: List<CharacterVoiceDesignRecord>,
        val mimoEngineName: String,
        val availableVoiceIds: Set<String>,
        val directorStatus: MimoDirectorStatus,
    )

    companion object {
        private const val DEFAULT_OPENING_SCAN_CHAPTERS = 3

        internal fun filterStatusForBook(
            status: MimoDirectorStatus,
            bookUrl: String,
        ): MimoDirectorStatus = when (status) {
            MimoDirectorStatus.Idle -> status
            is MimoDirectorStatus.AnalyzingChapter ->
                if (status.bookUrl == bookUrl) status else MimoDirectorStatus.Idle
            is MimoDirectorStatus.CastingRole ->
                if (status.bookUrl == bookUrl) status else MimoDirectorStatus.Idle
            is MimoDirectorStatus.Ready ->
                if (status.bookUrl == bookUrl) status else MimoDirectorStatus.Idle
            is MimoDirectorStatus.Error ->
                if (status.bookUrl == bookUrl) status else MimoDirectorStatus.Idle
        }

        internal fun statusSortRank(status: VoiceDesignStatus): Int = when (status) {
            VoiceDesignStatus.LOCKED -> 0
            VoiceDesignStatus.CANDIDATES_READY -> 1
            VoiceDesignStatus.DESIGNING -> 2
            VoiceDesignStatus.UNASSIGNED -> 3
            VoiceDesignStatus.FALLBACK_PRESET -> 4
        }

        internal fun toRoleCardUi(
            record: CharacterVoiceDesignRecord,
            availableVoiceIds: Set<String>,
            lockedCandidateId: String?,
        ): MimoRoleCardUi {
            val effectiveLockedVoiceId = record.lockedVoiceId
                ?.takeIf { availableVoiceIds.isEmpty() || it in availableVoiceIds }
            val candidates = record.candidates.map { candidate ->
                MimoCandidateUi(
                    id = candidate.id,
                    filePath = candidate.filePath,
                    durationMs = candidate.durationMs,
                    fileBytes = candidate.fileBytes,
                    isLockedSample = record.status == VoiceDesignStatus.LOCKED &&
                        ((lockedCandidateId != null && candidate.id == lockedCandidateId) ||
                            (!record.lockedSamplePath.isNullOrBlank() &&
                                candidate.filePath == record.lockedSamplePath)),
                )
            }.toImmutableList()
            return MimoRoleCardUi(
                characterKey = record.characterKey,
                characterName = record.characterName,
                aliases = record.aliases.toImmutableList(),
                gender = record.gender,
                age = record.age,
                isExtra = record.isExtra,
                dialogueCount = record.dialogueCount,
                voiceDesignPrompt = record.voiceDesignPrompt,
                status = record.status,
                candidates = candidates,
                lockedSamplePath = record.lockedSamplePath,
                lockedVoiceId = effectiveLockedVoiceId,
                userLocked = record.userLocked,
            )
        }
    }
}
