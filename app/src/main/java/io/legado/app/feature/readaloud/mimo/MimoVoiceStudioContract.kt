package io.legado.app.feature.readaloud.mimo

import androidx.compose.runtime.Stable
import io.legado.app.domain.model.readaloud.mimo.MimoDirectorStatus
import io.legado.app.domain.model.readaloud.mimo.VoiceDesignStatus
import kotlinx.collections.immutable.ImmutableList
import kotlinx.collections.immutable.ImmutableSet
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentSetOf

@Stable
data class MimoVoiceStudioUiState(
    val bookUrl: String = "",
    val bookName: String = "",
    val currentChapterIndex: Int = 0,
    val currentChapterTitle: String = "",
    val currentChapterAnnotationCount: Int = 0,
    val isLoading: Boolean = true,
    val hasMimoEngine: Boolean = false,
    val mimoEngineName: String = "",
    val directorStatus: MimoDirectorStatus = MimoDirectorStatus.Idle,
    val scanningOpeningChapters: Boolean = false,
    val directingCurrentChapter: Boolean = false,
    val coreCharacters: ImmutableList<MimoRoleCardUi> = persistentListOf(),
    val extraCharacters: ImmutableList<MimoRoleCardUi> = persistentListOf(),
    val expandedCharacterKey: String? = null,
    val extrasExpanded: Boolean = false,
    val designingCharacterKeys: ImmutableSet<String> = persistentSetOf(),
    val busyCharacterKeys: ImmutableSet<String> = persistentSetOf(),
    val playingCandidateId: String? = null,
)

@Stable
data class MimoRoleCardUi(
    val characterKey: String,
    val characterName: String,
    val aliases: ImmutableList<String> = persistentListOf(),
    val gender: String? = null,
    val age: String? = null,
    val isExtra: Boolean = false,
    val dialogueCount: Int = 0,
    val voiceDesignPrompt: String = "",
    val status: VoiceDesignStatus = VoiceDesignStatus.UNASSIGNED,
    val candidates: ImmutableList<MimoCandidateUi> = persistentListOf(),
    val lockedSamplePath: String? = null,
    val lockedVoiceId: String? = null,
    val userLocked: Boolean = false,
)

@Stable
data class MimoCandidateUi(
    val id: String,
    val filePath: String,
    val durationMs: Long,
    val fileBytes: Long,
    val isLockedSample: Boolean = false,
)

sealed interface MimoVoiceStudioIntent {
    data object Refresh : MimoVoiceStudioIntent
    data object ScanOpeningChapters : MimoVoiceStudioIntent
    data object DirectCurrentChapter : MimoVoiceStudioIntent
    data class ToggleExpandCharacter(val characterKey: String) : MimoVoiceStudioIntent
    data object ToggleExtrasSection : MimoVoiceStudioIntent
    data class SaveVoicePrompt(
        val characterKey: String,
        val prompt: String,
    ) : MimoVoiceStudioIntent

    data class DrawCandidates(
        val characterKey: String,
        val promptOverride: String? = null,
        val count: Int = 3,
    ) : MimoVoiceStudioIntent

    data class TogglePlayCandidate(
        val candidateId: String,
        val filePath: String,
    ) : MimoVoiceStudioIntent

    data object StopPlayback : MimoVoiceStudioIntent
    data class LockCandidate(
        val characterKey: String,
        val candidateId: String,
    ) : MimoVoiceStudioIntent

    data class ResetToPreset(val characterKey: String) : MimoVoiceStudioIntent
    data class PromoteExtraToCustomVoice(val characterKey: String) : MimoVoiceStudioIntent
}

sealed interface MimoVoiceStudioEffect {
    data class ShowToast(val message: String) : MimoVoiceStudioEffect
}
