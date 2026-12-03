package io.legado.app.domain.gateway

import io.legado.app.domain.model.readaloud.mimo.ChapterDirectorScript
import io.legado.app.domain.model.readaloud.mimo.CharacterVoiceDesignRecord
import io.legado.app.domain.model.readaloud.mimo.DirectorCueAnnotation
import kotlinx.coroutines.flow.Flow

/**
 * MiMo AI 导演剧本与角色音色设计 Sidecar 存储网关。
 * 零 `legado.db` 迁移：底层由文件系统 Sidecar 与内存缓存实现。
 */
interface MimoDirectorGateway {
    suspend fun getChapterScript(bookUrl: String, chapterIndex: Int): ChapterDirectorScript?
    suspend fun saveChapterScript(script: ChapterDirectorScript)
    fun observeChapterScript(bookUrl: String, chapterIndex: Int): Flow<ChapterDirectorScript?>
    suspend fun findAnnotationForCue(
        bookUrl: String,
        chapterIndex: Int,
        chapterStart: Int,
        chapterEnd: Int,
    ): DirectorCueAnnotation?

    suspend fun getBookCharacters(bookUrl: String): List<CharacterVoiceDesignRecord>
    fun observeBookCharacters(bookUrl: String): Flow<List<CharacterVoiceDesignRecord>>
    suspend fun getCharacter(bookUrl: String, characterKey: String): CharacterVoiceDesignRecord?
    suspend fun upsertCharacter(record: CharacterVoiceDesignRecord)
    suspend fun deleteBookData(bookUrl: String)
}
