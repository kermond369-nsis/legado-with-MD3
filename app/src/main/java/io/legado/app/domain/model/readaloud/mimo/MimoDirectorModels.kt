package io.legado.app.domain.model.readaloud.mimo

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * 导演剧本中针对单条朗读片段的表演标注。
 * 所有持久化字段均固定 [SerializedName]，避免 R8 混淆导致 Sidecar JSON 无法反序列化。
 */
@Keep
data class DirectorCueAnnotation(
    @SerializedName("chapterStart") val chapterStart: Int = 0,
    @SerializedName("chapterEnd") val chapterEnd: Int = 0,
    @SerializedName("speakerName") val speakerName: String = "",
    @SerializedName("segmentType") val segmentType: String = TYPE_UNKNOWN,
    @SerializedName("directorInstruction") val directorInstruction: String? = null,
    @SerializedName("audioTags") val audioTags: List<String> = emptyList(),
    @SerializedName("characterKey") val characterKey: String? = null,
    @SerializedName("emotion") val emotion: String? = null,
) {
    companion object {
        const val TYPE_NARRATOR = "narrator"
        const val TYPE_DIALOGUE = "dialogue"
        const val TYPE_THOUGHT = "thought"
        const val TYPE_UNKNOWN = "unknown"
    }
}

/**
 * 单章完整 AI 导演剧本（落盘于 Sidecar `chapter_<index>.json`）。
 */
@Keep
data class ChapterDirectorScript(
    @SerializedName("bookUrl") val bookUrl: String = "",
    @SerializedName("chapterIndex") val chapterIndex: Int = 0,
    @SerializedName("contentHash") val contentHash: String = "",
    @SerializedName("annotations") val annotations: List<DirectorCueAnnotation> = emptyList(),
    @SerializedName("generatedAtMs") val generatedAtMs: Long = System.currentTimeMillis(),
    @SerializedName("modelId") val modelId: String = "",
)

/**
 * 角色自定义音色（voicedesign -> voiceclone）生命周期状态。
 */
@Keep
enum class VoiceDesignStatus {
    @SerializedName("UNASSIGNED")
    UNASSIGNED,

    @SerializedName("DESIGNING")
    DESIGNING,

    @SerializedName("CANDIDATES_READY")
    CANDIDATES_READY,

    @SerializedName("LOCKED")
    LOCKED,

    @SerializedName("FALLBACK_PRESET")
    FALLBACK_PRESET,
}

/**
 * 单次 `mimo-v2.5-tts-voicedesign` 抽卡生成的试听候选样本（本地 MP3）。
 */
@Keep
data class VoiceDesignCandidate(
    @SerializedName("id") val id: String = "",
    @SerializedName("filePath") val filePath: String = "",
    @SerializedName("durationMs") val durationMs: Long = 0L,
    @SerializedName("fileBytes") val fileBytes: Long = 0L,
    @SerializedName("createdAtMs") val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * 单本书单个角色的音色档案与抽卡/锁盘状态（落盘于 Sidecar `characters.json`）。
 */
@Keep
data class CharacterVoiceDesignRecord(
    @SerializedName("bookUrl") val bookUrl: String = "",
    @SerializedName("characterKey") val characterKey: String = "",
    @SerializedName("characterName") val characterName: String = "",
    @SerializedName("aliases") val aliases: List<String> = emptyList(),
    @SerializedName("gender") val gender: String? = null,
    @SerializedName("age") val age: String? = null,
    @SerializedName("isExtra") val isExtra: Boolean = false,
    @SerializedName("dialogueCount") val dialogueCount: Int = 0,
    @SerializedName("voiceDesignPrompt") val voiceDesignPrompt: String = "",
    @SerializedName("status") val status: VoiceDesignStatus = VoiceDesignStatus.UNASSIGNED,
    @SerializedName("candidates") val candidates: List<VoiceDesignCandidate> = emptyList(),
    @SerializedName("lockedSamplePath") val lockedSamplePath: String? = null,
    @SerializedName("lockedSampleSha256") val lockedSampleSha256: String? = null,
    @SerializedName("lockedVoiceId") val lockedVoiceId: String? = null,
    @SerializedName("userLocked") val userLocked: Boolean = false,
    @SerializedName("updatedAtMs") val updatedAtMs: Long = System.currentTimeMillis(),
    @SerializedName("profileId") val profileId: String? = null,
)

/**
 * AI 导演与自动造音色后台调度实时状态。
 */
sealed interface MimoDirectorStatus {
    data object Idle : MimoDirectorStatus

    data class AnalyzingChapter(
        val bookUrl: String,
        val chapterIndex: Int,
        val chapterTitle: String = "",
    ) : MimoDirectorStatus

    data class CastingRole(
        val bookUrl: String,
        val characterKey: String,
        val characterName: String,
    ) : MimoDirectorStatus

    data class Ready(
        val bookUrl: String,
        val chapterIndex: Int,
        val annotationCount: Int = 0,
        val updatedAtMs: Long = System.currentTimeMillis(),
    ) : MimoDirectorStatus

    data class Error(
        val bookUrl: String,
        val chapterIndex: Int? = null,
        val message: String,
    ) : MimoDirectorStatus
}

/**
 * 导演剧本落盘就绪事件：供 `HttpReadAloudService` 订阅并在主线程安全热替换未入队队列，零循环依赖。
 */
data class DirectorScriptReadyEvent(
    val bookUrl: String,
    val chapterIndex: Int,
    val contentHash: String,
)

object MimoDirectorEventBus {
    private val _events = MutableSharedFlow<DirectorScriptReadyEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<DirectorScriptReadyEvent> = _events.asSharedFlow()

    fun emit(event: DirectorScriptReadyEvent): Boolean = _events.tryEmit(event)

    fun emit(bookUrl: String, chapterIndex: Int, contentHash: String): Boolean =
        _events.tryEmit(DirectorScriptReadyEvent(bookUrl, chapterIndex, contentHash))
}
