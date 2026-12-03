package io.legado.app.data.repository

import android.content.Context
import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName
import io.legado.app.domain.gateway.MimoDirectorGateway
import io.legado.app.domain.model.readaloud.mimo.ChapterDirectorScript
import io.legado.app.domain.model.readaloud.mimo.CharacterVoiceDesignRecord
import io.legado.app.domain.model.readaloud.mimo.DirectorCueAnnotation
import io.legado.app.utils.GSON
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * 基于应用私有目录 Sidecar JSON 文件的 [MimoDirectorGateway] 实现。
 *
 * 目录布局：`<rootDir>/<bookSha256>/characters.json` 与 `chapter_<index>.json`。
 * 写入采用同目录临时文件 + 原子替换，配合内存 LRU 缓存与 `MutableStateFlow`，
 * 零 `legado.db` 数据库版本/Schema 改动。
 */
class MimoDirectorRepository(
    private val rootDir: File,
) : MimoDirectorGateway {

    constructor(context: Context) : this(File(context.filesDir, DIR_NAME))

    private val cacheLock = Any()
    private val bookLocks = ConcurrentHashMap<String, Mutex>()

    private val scriptCache = object : LinkedHashMap<Pair<String, Int>, ChapterDirectorScript>(
        MAX_CACHED_SCRIPTS,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Pair<String, Int>, ChapterDirectorScript>?,
        ): Boolean = size > MAX_CACHED_SCRIPTS
    }

    private val charactersCache = object : LinkedHashMap<String, List<CharacterVoiceDesignRecord>>(
        MAX_CACHED_BOOKS,
        0.75f,
        true,
    ) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, List<CharacterVoiceDesignRecord>>?,
        ): Boolean = size > MAX_CACHED_BOOKS
    }

    private val scriptFlows = ConcurrentHashMap<Pair<String, Int>, MutableStateFlow<ChapterDirectorScript?>>()
    private val charactersFlows = ConcurrentHashMap<String, MutableStateFlow<List<CharacterVoiceDesignRecord>>>()

    override suspend fun getChapterScript(
        bookUrl: String,
        chapterIndex: Int,
    ): ChapterDirectorScript? {
        if (bookUrl.isBlank() || chapterIndex < 0) return null
        val key = bookUrl to chapterIndex
        synchronized(cacheLock) {
            scriptCache[key]?.let { return it }
        }
        return withContext(Dispatchers.IO) {
            bookMutex(bookUrl).withLock {
                synchronized(cacheLock) {
                    scriptCache[key]?.let { return@withLock it }
                }
                val loaded = readJson<ChapterDirectorScript>(chapterFile(bookUrl, chapterIndex))
                    ?: return@withLock null
                synchronized(cacheLock) {
                    scriptCache[key] = loaded
                }
                scriptFlows[key]?.value = loaded
                loaded
            }
        }
    }

    override suspend fun saveChapterScript(script: ChapterDirectorScript) {
        if (script.bookUrl.isBlank() || script.chapterIndex < 0) return
        val key = script.bookUrl to script.chapterIndex
        withContext(Dispatchers.IO) {
            bookMutex(script.bookUrl).withLock {
                writeJsonAtomic(chapterFile(script.bookUrl, script.chapterIndex), script)
                synchronized(cacheLock) {
                    scriptCache[key] = script
                }
                scriptFlows.getOrPut(key) { MutableStateFlow(script) }.value = script
            }
        }
    }

    override fun observeChapterScript(
        bookUrl: String,
        chapterIndex: Int,
    ): Flow<ChapterDirectorScript?> = flow {
        val key = bookUrl to chapterIndex
        val state = scriptFlows.getOrPut(key) { MutableStateFlow(null) }
        val loaded = getChapterScript(bookUrl, chapterIndex)
        if (state.value == null && loaded != null) {
            state.value = loaded
        }
        emitAll(state)
    }

    override suspend fun findAnnotationForCue(
        bookUrl: String,
        chapterIndex: Int,
        chapterStart: Int,
        chapterEnd: Int,
    ): DirectorCueAnnotation? {
        if (bookUrl.isBlank() || chapterIndex < 0 || chapterEnd <= chapterStart) return null
        val script = getChapterScript(bookUrl, chapterIndex) ?: return null
        return matchDirectorCueAnnotation(script.annotations, chapterStart, chapterEnd)
    }

    override suspend fun getBookCharacters(bookUrl: String): List<CharacterVoiceDesignRecord> {
        if (bookUrl.isBlank()) return emptyList()
        synchronized(cacheLock) {
            charactersCache[bookUrl]?.let { return it }
        }
        return withContext(Dispatchers.IO) {
            bookMutex(bookUrl).withLock {
                loadCharactersLocked(bookUrl)
            }
        }
    }

    override fun observeBookCharacters(bookUrl: String): Flow<List<CharacterVoiceDesignRecord>> = flow {
        val state = charactersFlows.getOrPut(bookUrl) { MutableStateFlow(emptyList()) }
        val loaded = getBookCharacters(bookUrl)
        if (state.value.isEmpty() && loaded.isNotEmpty()) {
            state.value = loaded
        }
        emitAll(state)
    }

    override suspend fun getCharacter(
        bookUrl: String,
        characterKey: String,
    ): CharacterVoiceDesignRecord? {
        if (bookUrl.isBlank() || characterKey.isBlank()) return null
        return getBookCharacters(bookUrl).firstOrNull { it.characterKey == characterKey }
    }

    override suspend fun upsertCharacter(record: CharacterVoiceDesignRecord) {
        if (record.bookUrl.isBlank() || record.characterKey.isBlank()) return
        withContext(Dispatchers.IO) {
            bookMutex(record.bookUrl).withLock {
                val existing = loadCharactersLocked(record.bookUrl)
                val updated = existing
                    .filterNot { it.characterKey == record.characterKey }
                    .plus(record)
                    .sortedWith(
                        compareBy<CharacterVoiceDesignRecord> { it.isExtra }
                            .thenByDescending { it.dialogueCount }
                            .thenBy { it.characterName },
                    )
                writeJsonAtomic(
                    charactersFile(record.bookUrl),
                    CharactersSidecarFile(
                        version = SCHEMA_VERSION,
                        bookUrl = record.bookUrl,
                        characters = updated,
                    ),
                )
                synchronized(cacheLock) {
                    charactersCache[record.bookUrl] = updated
                }
                charactersFlows.getOrPut(record.bookUrl) { MutableStateFlow(updated) }.value = updated
            }
        }
    }

    override suspend fun deleteBookData(bookUrl: String) {
        if (bookUrl.isBlank()) return
        withContext(Dispatchers.IO) {
            bookMutex(bookUrl).withLock {
                bookDir(bookUrl).deleteRecursively()
                synchronized(cacheLock) {
                    charactersCache.remove(bookUrl)
                    val iterator = scriptCache.entries.iterator()
                    while (iterator.hasNext()) {
                        if (iterator.next().key.first == bookUrl) {
                            iterator.remove()
                        }
                    }
                }
                charactersFlows[bookUrl]?.value = emptyList()
                scriptFlows.entries.forEach { (key, flow) ->
                    if (key.first == bookUrl) {
                        flow.value = null
                    }
                }
            }
        }
    }

    private fun loadCharactersLocked(bookUrl: String): List<CharacterVoiceDesignRecord> {
        synchronized(cacheLock) {
            charactersCache[bookUrl]?.let { return it }
        }
        val stored = readJson<CharactersSidecarFile>(charactersFile(bookUrl))
            ?.characters
            .orEmpty()
            .filter { it.characterKey.isNotBlank() }
        synchronized(cacheLock) {
            charactersCache[bookUrl] = stored
        }
        charactersFlows[bookUrl]?.value = stored
        return stored
    }

    private fun bookMutex(bookUrl: String): Mutex =
        bookLocks.computeIfAbsent(bookUrl) { Mutex() }

    private fun bookDir(bookUrl: String): File =
        File(rootDir, sha256Hex(bookUrl))

    private fun charactersFile(bookUrl: String): File =
        File(bookDir(bookUrl), CHARACTERS_FILE_NAME)

    private fun chapterFile(bookUrl: String, chapterIndex: Int): File =
        File(bookDir(bookUrl), "chapter_$chapterIndex.json")

    private inline fun <reified T> readJson(file: File): T? {
        if (!file.isFile) return null
        return runCatching {
            val text = file.readText(StandardCharsets.UTF_8)
            if (text.isBlank()) null else GSON.fromJson(text, T::class.java)
        }.getOrNull()
    }

    private fun writeJsonAtomic(target: File, payload: Any) {
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val json = GSON.toJson(payload)
        val tmp = File(parent ?: rootDir, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            tmp.writeText(json, StandardCharsets.UTF_8)
            val moved = runCatching {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
                true
            }.recoverCatching {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
                true
            }.getOrDefault(false)
            if (!moved && !tmp.renameTo(target)) {
                target.writeText(json, StandardCharsets.UTF_8)
                tmp.delete()
            }
        } finally {
            if (tmp.exists()) {
                tmp.delete()
            }
        }
    }

    @Keep
    private data class CharactersSidecarFile(
        @SerializedName("version") val version: Int = SCHEMA_VERSION,
        @SerializedName("bookUrl") val bookUrl: String = "",
        @SerializedName("characters") val characters: List<CharacterVoiceDesignRecord> = emptyList(),
    )

    companion object {
        const val DIR_NAME = "mimo_director"
        private const val CHARACTERS_FILE_NAME = "characters.json"
        private const val SCHEMA_VERSION = 1
        private const val MAX_CACHED_SCRIPTS = 32
        private const val MAX_CACHED_BOOKS = 16

        private const val HEX_CHARS = "0123456789abcdef"

        internal fun sha256Hex(value: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(value.toByteArray(StandardCharsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        /**
         * 为播放单元 `[chapterStart, chapterEnd)` 匹配最佳导演标注：
         * 1) 精确区间命中优先；
         * 2) 包含当前 cue 的最小标注区间；
         * 3) 最大有效字符重叠的标注。
         */
        internal fun matchDirectorCueAnnotation(
            annotations: List<DirectorCueAnnotation>,
            chapterStart: Int,
            chapterEnd: Int,
        ): DirectorCueAnnotation? {
            if (annotations.isEmpty() || chapterEnd <= chapterStart) return null
            annotations.firstOrNull {
                it.chapterStart == chapterStart && it.chapterEnd == chapterEnd
            }?.let { return it }

            val containing = annotations
                .filter { it.chapterStart <= chapterStart && it.chapterEnd >= chapterEnd }
                .minByOrNull { it.chapterEnd - it.chapterStart }
            if (containing != null) return containing

            var best: DirectorCueAnnotation? = null
            var bestOverlap = 0
            for (annotation in annotations) {
                val overlap = minOf(annotation.chapterEnd, chapterEnd) -
                    maxOf(annotation.chapterStart, chapterStart)
                if (overlap > bestOverlap) {
                    bestOverlap = overlap
                    best = annotation
                }
            }
            return best
        }
    }
}
