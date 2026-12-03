package io.legado.app.help.readaloud.director

import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.gateway.MimoDirectorGateway
import io.legado.app.domain.model.readaloud.CanonicalSpeechParagraph
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.ContentSplitPolicies
import io.legado.app.domain.model.readaloud.ContentSplitPolicy
import io.legado.app.domain.model.readaloud.SpeechIdentity
import io.legado.app.domain.model.readaloud.mimo.MimoDirectorStatus
import io.legado.app.help.book.BookHelp
import io.legado.app.help.book.isLocal
import io.legado.app.help.readaloud.mimo.ErrorSanitizer
import io.legado.app.help.readaloud.mimo.MimoTtsOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * MiMo AI 导演后台协程调度器：
 * - 支持 0ms 规则起播后后台静默分析当前章（防重入去重）；
 * - 章节朗读进度达到 **55%** 时后台静默预分析下一章（仅当下一章正文已缓存/本地存在时，严禁触发在线抓章）；
 * - 通过 [observeStatus] 向 UI 暴露当前导演调度进度。
 */
class MimoBackgroundDirectorScheduler internal constructor(
    private val chapterDirectorUseCase: MimoChapterDirectorUseCase,
    private val directorGateway: MimoDirectorGateway,
    private val cloudTtsEngineGateway: CloudTtsEngineGateway,
    private val chapterProvider: suspend (String, Int) -> BookChapter?,
    private val hasCachedContent: (Book, BookChapter) -> Boolean,
    private val scope: CoroutineScope,
) {

    constructor(
        chapterDirectorUseCase: MimoChapterDirectorUseCase,
        directorGateway: MimoDirectorGateway,
        cloudTtsEngineGateway: CloudTtsEngineGateway,
    ) : this(
        chapterDirectorUseCase = chapterDirectorUseCase,
        directorGateway = directorGateway,
        cloudTtsEngineGateway = cloudTtsEngineGateway,
        chapterProvider = { bookUrl, index ->
            withContext(Dispatchers.IO) {
                appDb.bookChapterDao.getChapter(bookUrl, index)
            }
        },
        hasCachedContent = { book, chapter -> book.isLocal || BookHelp.hasContent(book, chapter) },
        scope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, throwable ->
                val sanitized = safeSanitize(
                    throwable.message ?: throwable.javaClass.simpleName,
                    "AI 导演后台任务异常",
                )
                runCatching { AppLog.put("MiMo AI 导演后台协程异常: $sanitized", throwable) }
            },
        ),
    )

    private val _status = MutableStateFlow<MimoDirectorStatus>(MimoDirectorStatus.Idle)
    private val activeJobs = ConcurrentHashMap<Pair<String, Int>, Job>()
    private val preAnalysisAttempted = Collections.newSetFromMap(ConcurrentHashMap<Pair<String, Int>, Boolean>())

    fun observeStatus(): StateFlow<MimoDirectorStatus> = _status.asStateFlow()

    fun scheduleCurrentChapter(
        book: Book,
        chapter: BookChapter,
        paragraphs: List<CanonicalSpeechParagraph>? = null,
        splitPolicy: ContentSplitPolicy = ContentSplitPolicies.Paragraph,
        forceReanalyze: Boolean = false,
        preferredEngineId: String? = null,
    ) {
        if (book.bookUrl.isBlank() || chapter.index < 0 || chapter.isVolume) return
        val key = book.bookUrl to chapter.index
        val existingJob = activeJobs[key]
        if (existingJob?.isActive == true && !forceReanalyze) return
        if (forceReanalyze) {
            existingJob?.cancel()
        }

        val job = scope.launch {
            try {
                if (!forceReanalyze && !isDirectorModeEnabled(preferredEngineId)) return@launch
                if (!forceReanalyze && !paragraphs.isNullOrEmpty()) {
                    val existing = directorGateway.getChapterScript(book.bookUrl, chapter.index)
                    val hash = SpeechIdentity.chapterContentHash(paragraphs)
                    if (existing != null && existing.contentHash == hash && existing.annotations.isNotEmpty()) {
                        _status.value = MimoDirectorStatus.Ready(
                            bookUrl = book.bookUrl,
                            chapterIndex = chapter.index,
                            annotationCount = existing.annotations.size,
                            updatedAtMs = existing.generatedAtMs,
                        )
                        return@launch
                    }
                }
                _status.value = MimoDirectorStatus.AnalyzingChapter(
                    bookUrl = book.bookUrl,
                    chapterIndex = chapter.index,
                    chapterTitle = chapter.title,
                )
                val result = chapterDirectorUseCase.analyzeChapter(
                    book = book,
                    chapter = chapter,
                    paragraphs = paragraphs,
                    splitPolicy = splitPolicy,
                    forceReanalyze = forceReanalyze,
                    preferredMimoEngineId = preferredEngineId,
                )
                result.onSuccess { script ->
                    _status.value = MimoDirectorStatus.Ready(
                        bookUrl = script.bookUrl,
                        chapterIndex = script.chapterIndex,
                        annotationCount = script.annotations.size,
                        updatedAtMs = script.generatedAtMs,
                    )
                }.onFailure { error ->
                    if (error is CancellationException) throw error
                    val sanitized = safeSanitize(
                        error.message ?: error.javaClass.simpleName,
                        "AI 导演分析失败",
                    )
                    runCatching { AppLog.put("MiMo AI 导演分析失败(第${chapter.index + 1}章): $sanitized", error) }
                    _status.value = MimoDirectorStatus.Error(
                        bookUrl = book.bookUrl,
                        chapterIndex = chapter.index,
                        message = sanitized,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                val sanitized = safeSanitize(
                    error.message ?: error.javaClass.simpleName,
                    "AI 导演分析失败",
                )
                runCatching { AppLog.put("MiMo AI 导演分析异常(第${chapter.index + 1}章): $sanitized", error) }
                _status.value = MimoDirectorStatus.Error(
                    bookUrl = book.bookUrl,
                    chapterIndex = chapter.index,
                    message = sanitized,
                )
            } finally {
                currentCoroutineContext()[Job]?.let { activeJobs.remove(key, it) }
            }
        }
        activeJobs[key] = job
    }

    /**
     * 当章节朗读进度达到 [PRE_ANALYZE_PROGRESS_THRESHOLD]（55%）时，后台静默预分析下一章。
     * 仅对本地/已缓存的下一章触发，绝不触发未缓存章节的在线下载。
     */
    fun onChapterProgress(
        book: Book,
        currentChapterIndex: Int,
        progressRatio: Float,
        splitPolicy: ContentSplitPolicy = ContentSplitPolicies.Paragraph,
        preferredEngineId: String? = null,
    ) {
        if (book.bookUrl.isBlank() || currentChapterIndex < 0) return
        if (!progressRatio.isFinite() || progressRatio < PRE_ANALYZE_PROGRESS_THRESHOLD) return
        val nextIndex = currentChapterIndex + 1
        val nextKey = book.bookUrl to nextIndex
        if (!preAnalysisAttempted.add(nextKey)) return
        if (activeJobs[nextKey]?.isActive == true) return

        val job = scope.launch {
            try {
                if (!isDirectorModeEnabled(preferredEngineId)) {
                    preAnalysisAttempted.remove(nextKey)
                    return@launch
                }
                val nextChapter = chapterProvider(book.bookUrl, nextIndex)
                if (nextChapter == null || nextChapter.isVolume) return@launch
                if (!hasCachedContent(book, nextChapter)) {
                    // 未缓存章节不触发在线抓章；允许稍后缓存完成后重试
                    preAnalysisAttempted.remove(nextKey)
                    return@launch
                }
                val alreadyExists = directorGateway.getChapterScript(book.bookUrl, nextIndex)
                if (alreadyExists != null && alreadyExists.annotations.isNotEmpty()) return@launch

                val result = chapterDirectorUseCase.analyzeChapter(
                    book = book,
                    chapter = nextChapter,
                    paragraphs = null,
                    splitPolicy = splitPolicy,
                    forceReanalyze = false,
                    preferredMimoEngineId = preferredEngineId,
                )
                result.onFailure { error ->
                    if (error is CancellationException) throw error
                    val sanitized = safeSanitize(
                        error.message ?: error.javaClass.simpleName,
                        "预分析下一章失败",
                    )
                    runCatching {
                        AppLog.put("MiMo 预分析下一章失败(第${nextIndex + 1}章): $sanitized", error)
                    }
                }
            } catch (cancelled: CancellationException) {
                preAnalysisAttempted.remove(nextKey)
                throw cancelled
            } catch (error: Throwable) {
                val sanitized = safeSanitize(
                    error.message ?: error.javaClass.simpleName,
                    "预分析下一章异常",
                )
                runCatching {
                    AppLog.put("MiMo 预分析下一章异常(第${nextIndex + 1}章): $sanitized", error)
                }
            } finally {
                currentCoroutineContext()[Job]?.let { activeJobs.remove(nextKey, it) }
            }
        }
        activeJobs[nextKey] = job
    }

    fun cancelBook(bookUrl: String) {
        if (bookUrl.isBlank()) return
        activeJobs.entries.forEach { (key, job) ->
            if (key.first == bookUrl) {
                job.cancel()
                activeJobs.remove(key)
            }
        }
        preAnalysisAttempted.removeIf { it.first == bookUrl }
        val current = _status.value
        val matchesBook = when (current) {
            is MimoDirectorStatus.AnalyzingChapter -> current.bookUrl == bookUrl
            is MimoDirectorStatus.CastingRole -> current.bookUrl == bookUrl
            is MimoDirectorStatus.Ready -> current.bookUrl == bookUrl
            is MimoDirectorStatus.Error -> current.bookUrl == bookUrl
            MimoDirectorStatus.Idle -> false
        }
        if (matchesBook) {
            _status.value = MimoDirectorStatus.Idle
        }
    }

    private suspend fun isDirectorModeEnabled(preferredEngineId: String? = null): Boolean {
        if (!preferredEngineId.isNullOrBlank()) {
            val preferred = cloudTtsEngineGateway.get(preferredEngineId)
            if (preferred != null &&
                preferred.provider == CloudTtsProviderType.Mimo &&
                preferred.enabled &&
                preferred.apiKey.isNotBlank()
            ) {
                return MimoTtsOptions.parse(preferred.optionsJson).directorModeEnabled
            }
        }
        val mimoEngines = cloudTtsEngineGateway.getAll()
            .filter { it.provider == CloudTtsProviderType.Mimo && it.enabled && it.apiKey.isNotBlank() }
        val active = mimoEngines.firstOrNull() ?: return false
        return MimoTtsOptions.parse(active.optionsJson).directorModeEnabled
    }

    companion object {
        const val PRE_ANALYZE_PROGRESS_THRESHOLD = 0.55f

        private fun safeSanitize(raw: String?, fallback: String): String =
            runCatching { ErrorSanitizer.sanitize(raw) }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: fallback
    }
}
