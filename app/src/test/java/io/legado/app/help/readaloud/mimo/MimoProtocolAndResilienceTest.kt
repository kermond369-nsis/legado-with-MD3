package io.legado.app.help.readaloud.mimo

import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpServer
import io.legado.app.domain.gateway.CloudTtsEngineGateway
import io.legado.app.domain.model.readaloud.CloudTtsAudio
import io.legado.app.domain.model.readaloud.CloudTtsEngine
import io.legado.app.domain.model.readaloud.CloudTtsProviderType
import io.legado.app.domain.model.readaloud.CloudTtsSynthesisRequest
import io.legado.app.domain.model.readaloud.CloudTtsVoiceConfig
import io.legado.app.domain.model.readaloud.CloudTtsVoiceDescriptor
import io.legado.app.domain.model.readaloud.ReadAloudPlaybackCue
import io.legado.app.domain.model.readaloud.ReadAloudVoice
import io.legado.app.domain.model.readaloud.SpeechEngineRoute
import io.legado.app.domain.model.readaloud.SpeechRoleType
import io.legado.app.domain.model.readaloud.SpeechVoiceRouter
import io.legado.app.domain.model.readaloud.mimo.ChapterDirectorScript
import io.legado.app.domain.model.readaloud.mimo.CharacterVoiceDesignRecord
import io.legado.app.domain.model.readaloud.mimo.DirectorCueAnnotation
import io.legado.app.domain.model.readaloud.mimo.VoiceDesignCandidate
import io.legado.app.domain.model.readaloud.mimo.VoiceDesignStatus
import io.legado.app.help.readaloud.director.MimoChapterDirectorUseCase
import io.legado.app.help.readaloud.playback.CloudTtsAudioSynthesizer
import io.legado.app.help.readaloud.playback.CloudTtsProvider
import io.legado.app.help.readaloud.playback.CloudTtsProviderRegistry
import io.legado.app.help.readaloud.playback.MimoCloudTtsProvider
import io.legado.app.utils.GSON
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class MimoProtocolAndResilienceTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val testHttpClient = OkHttpClient.Builder().build()

    @Before
    fun setUp() {
        MimoResilienceHub.resetAll()
    }

    @After
    fun tearDown() {
        MimoResilienceHub.resetAll()
    }

    @Test
    fun `MimoTtsOptions parse preserves defaults on empty or malformed json and clamps ranges`() {
        for (raw in listOf(null, "", "{}", "not-json", "[]")) {
            val opt = MimoTtsOptions.parse(raw)
            assertEquals(MimoKeyKind.AUTO, opt.resolvedKeyKind)
            assertEquals(MimoTransportMode.MP3, opt.resolvedTransportMode)
            assertEquals(9_000L, opt.attemptTimeoutMs)
            assertEquals(1, opt.maxRetries)
            assertFalse(opt.allowCellularVoiceClone)
            assertTrue(opt.fallbackToSystemTts)
            assertTrue(opt.directorModeEnabled)
            assertTrue(opt.autoVoiceDesignEnabled)
            assertEquals(50, opt.maxRpm)
        }

        val clamped = MimoTtsOptions.parse(
            """{"keyKind":"TOKEN_PLAN","transportMode":"HYBRID_FIRST_STREAM_PCM","attemptTimeoutMs":1000,"maxRetries":9,"allowCellularVoiceClone":true,"fallbackToSystemTts":false,"maxRpm":999}"""
        )
        assertEquals(MimoKeyKind.TOKEN_PLAN, clamped.resolvedKeyKind)
        assertEquals(MimoTransportMode.HYBRID_FIRST_STREAM_PCM, clamped.resolvedTransportMode)
        assertEquals(MimoTtsOptions.MIN_ATTEMPT_TIMEOUT_MS, clamped.attemptTimeoutMs)
        assertEquals(MimoTtsOptions.MAX_MAX_RETRIES, clamped.maxRetries)
        assertTrue(clamped.allowCellularVoiceClone)
        assertFalse(clamped.fallbackToSystemTts)
        assertEquals(MimoTtsOptions.MAX_MAX_RPM, clamped.maxRpm)

        val roundtrip = MimoTtsOptions.parse(MimoTtsOptions.toJson(clamped))
        assertEquals(clamped, roundtrip)
    }

    @Test
    fun `endpoint resolution routes tp ttp sk keys and detects mismatches and unsafe urls`() {
        val fakeTpKey = "tp-fake-tokenplan-0001"
        val fakeTtpKey = "ttp-fake-tokenplan-0002"
        val fakeSkKey = "sk-fake-payg-0003"

        assertEquals(MimoProtocolHelper.TOKEN_PLAN_BASE_URL, MimoProtocolHelper.resolveEndpoint(fakeTpKey).baseUrl)
        assertEquals(MimoProtocolHelper.TOKEN_PLAN_BASE_URL, MimoProtocolHelper.resolveEndpoint(fakeTtpKey).baseUrl)
        assertEquals(MimoProtocolHelper.PAYG_BASE_URL, MimoProtocolHelper.resolveEndpoint(fakeSkKey).baseUrl)

        assertNotNull(MimoProtocolHelper.detectEndpointMismatch(fakeTpKey, MimoProtocolHelper.PAYG_BASE_URL))
        assertNotNull(MimoProtocolHelper.detectEndpointMismatch(fakeSkKey, MimoProtocolHelper.TOKEN_PLAN_BASE_URL))
        assertNull(MimoProtocolHelper.detectEndpointMismatch(fakeTpKey, MimoProtocolHelper.TOKEN_PLAN_BASE_URL))
        assertNull(MimoProtocolHelper.detectEndpointMismatch(fakeTpKey, "http://127.0.0.1:18080/v1"))

        val strictMismatch = MimoProtocolHelper.resolveEndpoint(
            apiKey = fakeTpKey,
            configuredBaseUrl = MimoProtocolHelper.PAYG_BASE_URL,
            autoCorrectOfficialHost = false,
        )
        assertNotNull(strictMismatch.mismatchError)

        val autoCorrected = MimoProtocolHelper.resolveEndpoint(
            apiKey = fakeTpKey,
            configuredBaseUrl = MimoProtocolHelper.PAYG_BASE_URL,
            keyKindOption = MimoKeyKind.AUTO,
            autoCorrectOfficialHost = true,
        )
        assertNull(autoCorrected.mismatchError)
        assertNotNull(autoCorrected.warning)
        assertEquals(MimoProtocolHelper.TOKEN_PLAN_BASE_URL, autoCorrected.baseUrl)

        val explicitKindConflict = MimoProtocolHelper.resolveEndpoint(
            apiKey = fakeSkKey,
            keyKindOption = MimoKeyKind.TOKEN_PLAN,
        )
        assertNotNull(explicitKindConflict.mismatchError)

        assertTrue(EndpointUrlPolicy.isAllowed("https://api.xiaomimimo.com/v1"))
        assertTrue(EndpointUrlPolicy.isAllowed("http://localhost:8080/v1"))
        assertTrue(EndpointUrlPolicy.isAllowed("http://127.0.0.1:9000/v1"))
        assertTrue(EndpointUrlPolicy.isAllowed("http://[::1]:9000/v1"))
        assertFalse(EndpointUrlPolicy.isAllowed("http://api.xiaomimimo.com/v1"))
        assertFalse(EndpointUrlPolicy.isAllowed("ftp://example.com"))
    }

    @Test
    fun `ErrorSanitizer masks bearer headers api-key and key prefixes and truncates to 240 chars`() {
        val raw = "Failed Authorization: Bearer tp-secret123456 api-key: sk-secret654321 api_key=rawSecret999 " +
            "APIKEY: \"quotedSecret888\" and ttp-secret999999 " +
            "x".repeat(300)
        val sanitized = ErrorSanitizer.sanitize(raw)
        assertFalse(sanitized.contains("tp-secret123456"))
        assertFalse(sanitized.contains("sk-secret654321"))
        assertFalse(sanitized.contains("rawSecret999"))
        assertFalse(sanitized.contains("quotedSecret888"))
        assertFalse(sanitized.contains("ttp-secret999999"))
        assertTrue(sanitized.contains("Bearer ***"))
        assertTrue(sanitized.contains("api-key: ***"))
        assertTrue(sanitized.contains("api_key=***"))
        assertTrue(sanitized.length <= 240)
    }

    @Test
    fun `Android ICU4C regex safety guard forbids POSIX bracket and character-class traps across MiMo patterns`() {
        val patterns = linkedMapOf<String, String>().apply {
            putAll(MimoProtocolHelper.regexPatterns())
            put("MimoVoiceDesignClient.NON_ASCII_KEY_CHARS", MimoVoiceDesignClient.NON_ASCII_KEY_CHARS.pattern)
            put("MimoChapterDirectorUseCase.WHITESPACE_REGEX", MimoChapterDirectorUseCase.WHITESPACE_REGEX.pattern)
        }
        assertTrue("Expected MiMo regex registry to be non-empty", patterns.size >= 15)

        val violations = mutableListOf<String>()
        for ((name, pattern) in patterns) {
            // Confirm compiles cleanly on JVM too
            Regex(pattern)
            violations += findAndroidIcuRegexHazards(name, pattern)
        }
        assertTrue(
            "Found Android ICU4C regex hazards:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )

        // Confirm speed-word regex with (?:=|:) still strips speech/speaking rate directives
        val stripped = MimoProtocolHelper.stripSpeedWords("Calm tone, speech rate: 1.25x, speaking rate=2x, warm timbre")
        assertFalse(stripped.contains("speech rate", ignoreCase = true))
        assertFalse(stripped.contains("speaking rate", ignoreCase = true))
        assertTrue(stripped.contains("warm timbre"))
    }

    @Test
    fun `Gson deserialization of MiMo director models preserves non-null Kotlin defaults on partial JSON`() {
        val annotation = GSON.fromJson("{}", DirectorCueAnnotation::class.java)
        assertNotNull(annotation.speakerName)
        assertNotNull(annotation.segmentType)
        assertNotNull(annotation.audioTags)
        assertTrue(annotation.audioTags.isEmpty())

        val script = GSON.fromJson("{}", ChapterDirectorScript::class.java)
        assertNotNull(script.bookUrl)
        assertNotNull(script.contentHash)
        assertNotNull(script.annotations)
        assertNotNull(script.modelId)

        val record = GSON.fromJson("{}", CharacterVoiceDesignRecord::class.java)
        assertNotNull(record.bookUrl)
        assertNotNull(record.characterKey)
        assertNotNull(record.characterName)
        assertNotNull(record.aliases)
        assertNotNull(record.candidates)
        assertEquals(VoiceDesignStatus.UNASSIGNED, record.status)

        val candidate = GSON.fromJson("{}", VoiceDesignCandidate::class.java)
        assertNotNull(candidate.id)
        assertNotNull(candidate.filePath)
    }

    /**
     * 静态扫描正则串中的 Android ICU4C (`com.android.icu.util.regex.PatternNative`) 已知禁忌：
     * - 字符类 `[...]` 内出现 `[:` / `:]`（会被 ICU 解析为 POSIX/Unicode 属性并抛 PatternSyntaxException）；
     * - 字符类内出现未转义 `[`、`--`（ICU 差集）、`&&`（ICU 交集）；
     * - 字符类外出现未转义的 `]`。
     */
    private fun findAndroidIcuRegexHazards(name: String, pattern: String): List<String> {
        val issues = mutableListOf<String>()
        var inCharClass = false
        var escaped = false
        var i = 0
        while (i < pattern.length) {
            val ch = pattern[i]
            if (escaped) {
                escaped = false
                i++
                continue
            }
            if (ch == '\\') {
                escaped = true
                i++
                continue
            }
            if (!inCharClass) {
                if (ch == '[') {
                    inCharClass = true
                    if (i + 1 < pattern.length && pattern[i + 1] == ':') {
                        issues += "$name: character class starts with '[:' at index $i -> $pattern"
                    }
                } else if (ch == ']') {
                    issues += "$name: unescaped ']' outside character class at index $i -> $pattern"
                }
            } else {
                when {
                    ch == ']' -> inCharClass = false
                    ch == '[' -> issues += "$name: unescaped '[' inside character class at index $i -> $pattern"
                    ch == ':' && i + 1 < pattern.length && pattern[i + 1] == ']' -> {
                        issues += "$name: character class ends with ':]' at index $i -> $pattern"
                    }
                    ch == '-' && i + 1 < pattern.length && pattern[i + 1] == '-' -> {
                        issues += "$name: '--' inside character class at index $i -> $pattern"
                    }
                    ch == '&' && i + 1 < pattern.length && pattern[i + 1] == '&' -> {
                        issues += "$name: '&&' inside character class at index $i -> $pattern"
                    }
                }
            }
            i++
        }
        if (inCharClass) {
            issues += "$name: unclosed character class -> $pattern"
        }
        return issues
    }

    @Test
    fun `audio tag whitelist stripSpeedWords and fallback preset voice selection`() {
        assertEquals(
            listOf("[轻笑]", "[叹气]"),
            MimoProtocolHelper.sanitizeAudioTags(listOf("轻笑", "[未知标签]", "[叹气]", "[轻笑]", "[咳嗽]"), maxTags = 2),
        )
        assertEquals(
            "[轻笑]你好。",
            MimoProtocolHelper.formatAssistantText("你好。", style = "开心", audioTags = listOf("[轻笑]")),
        )
        assertEquals(
            "你好。",
            MimoProtocolHelper.formatAssistantText("[轻笑](开心)你好。", style = "开心", audioTags = listOf("[叹气]"), allowTags = false),
        )

        val cleaned = MimoProtocolHelper.stripSpeedWords("沉稳温润男声，语速偏慢，1.5倍速，fast pace，带着轻微沙哑")
        assertFalse(cleaned.contains("语速"))
        assertFalse(cleaned.contains("倍速"))
        assertFalse(cleaned.contains("fast pace", ignoreCase = true))
        assertTrue(cleaned.contains("沉稳温润男声"))
        assertTrue(cleaned.contains("带着轻微沙哑"))

        assertEquals("冰糖", MimoProtocolHelper.pickFallbackPresetVoice("female", "young"))
        assertEquals("茉莉", MimoProtocolHelper.pickFallbackPresetVoice("女", "adult"))
        assertEquals("苏打", MimoProtocolHelper.pickFallbackPresetVoice("male", "少年"))
        assertEquals("白桦", MimoProtocolHelper.pickFallbackPresetVoice("男"))
        assertEquals("mimo_default", MimoProtocolHelper.pickFallbackPresetVoice(null))
        assertEquals(9, MimoProtocolHelper.OFFICIAL_PRESET_VOICES.size)
    }

    @Test
    fun `SSE pcm16 odd-length chunks are 2-byte aligned and wrapped into valid WAV`() {
        val c1 = byteArrayOf(0x01, 0x02, 0x03)
        val c2 = byteArrayOf(0x04, 0x05, 0x06)
        val ssePayload = buildString {
            appendLine("""data: {"choices":[{"delta":{"audio":{"data":"${MimoProtocolHelper.encodeBase64(c1)}"}}}]}""")
            appendLine("""data: {"choices":[{"delta":{"audio":{"data":"${MimoProtocolHelper.encodeBase64(c2)}"}}}]}""")
            appendLine("data: [DONE]")
        }
        val buffer = Buffer().writeUtf8(ssePayload)
        val decoded = MimoProtocolHelper.decodeSsePcm16Stream(buffer)
        assertEquals(6, decoded.size)
        assertArrayEquals(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06), decoded)

        val wav = MimoProtocolHelper.pcm16MonoToWav(decoded, 24_000)
        assertEquals(44 + 6, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
    }

    @Test
    fun `pure Kotlin MP3 frame parser inspects MPEG2 24kHz frames and trims losslessly at 9s boundary`() {
        // 417 frames of MPEG2 Layer III 24kHz 48kbps mono (each frame = 576 samples = 24ms, 144 bytes) => 10008ms
        val mp3Over10s = buildSyntheticMpeg2Mp3(frameCount = 417, includeId3v2 = true)
        val info = MimoProtocolHelper.inspectMp3(mp3Over10s)
        assertTrue(info.valid)
        assertEquals(24_000, info.sampleRate)
        assertEquals(1, info.channels)
        assertEquals(48, info.bitrateKbps)
        assertEquals(417, info.frameCount)
        assertEquals(10_008L, info.durationMs)

        val trimmed = MimoProtocolHelper.trimMp3ToMaxDuration(mp3Over10s, 9_000L)
        val trimmedInfo = MimoProtocolHelper.inspectMp3(trimmed)
        assertTrue(trimmedInfo.valid)
        assertEquals(375, trimmedInfo.frameCount)
        assertEquals(9_000L, trimmedInfo.durationMs)
        assertEquals(375 * 144, trimmed.size)

        val invalid = MimoProtocolHelper.inspectMp3("not an mp3 file".toByteArray())
        assertFalse(invalid.valid)
    }

    @Test
    fun `MimoWeakNetworkBreaker trips after 2 failures cools down 15s and probes half-open`() {
        var now = 1_000L
        val breaker = MimoWeakNetworkBreaker(
            failureThreshold = 2,
            cooldownMs = 15_000L,
            clockMs = { now },
        )

        assertEquals(MimoBreakerState.CLOSED, breaker.currentState())
        assertTrue(breaker.allowRequest())

        // Non-network failure (e.g. 401/400) does not trip weak-network breaker
        breaker.recordFailure(countsForBreaker = false)
        breaker.recordFailure(countsForBreaker = false)
        assertEquals(MimoBreakerState.CLOSED, breaker.currentState())

        // 1st network failure -> still closed
        breaker.recordFailure(countsForBreaker = true)
        assertEquals(MimoBreakerState.CLOSED, breaker.currentState())
        assertTrue(breaker.allowRequest())

        // 2nd network failure -> OPEN
        breaker.recordFailure(countsForBreaker = true)
        assertEquals(MimoBreakerState.OPEN, breaker.currentState())
        assertFalse(breaker.allowRequest())
        assertEquals(15_000L, breaker.remainingCooldownMs())

        // Still cooling at +14_999ms
        now += 14_999L
        assertFalse(breaker.allowRequest())

        // Reaches 15_000ms -> HALF_OPEN single probe
        now += 1L
        assertEquals(MimoBreakerState.HALF_OPEN, breaker.currentState())
        assertTrue(breaker.allowRequest())
        assertFalse("Concurrent request during half-open probe must be blocked", breaker.allowRequest())

        // Probe cancelled releases slot without resetting half-open
        breaker.cancelProbe()
        assertTrue(breaker.allowRequest())

        // Probe failure immediately re-opens for another 15s
        breaker.recordFailure(countsForBreaker = true)
        assertEquals(MimoBreakerState.OPEN, breaker.currentState())
        assertFalse(breaker.allowRequest())

        // After another 15s, probe succeeds -> CLOSED
        now += 15_000L
        assertTrue(breaker.allowRequest())
        breaker.recordSuccess()
        assertEquals(MimoBreakerState.CLOSED, breaker.currentState())
        assertTrue(breaker.allowRequest())
    }

    @Test
    fun `MimoRateLimiter enforces token bucket wait when burst is exhausted`() = runBlocking {
        var now = 0L
        val delays = mutableListOf<Long>()
        val limiter = MimoRateLimiter(
            maxRpm = 60, // 1 token per 1000ms
            burstCapacity = 2,
            clockMs = { now },
            delayFn = { ms ->
                delays += ms
                now += ms
            },
        )

        limiter.acquire()
        limiter.acquire()
        assertTrue("Initial burst should not sleep", delays.isEmpty())

        limiter.acquire()
        assertEquals(1, delays.size)
        assertTrue("Third acquire at 60 RPM should wait ~1000ms", delays.first() in 950L..1050L)
    }

    @Test
    fun `MimoCallRunner cancels hung first attempt on timeout and succeeds on automatic retry`() = runBlocking {
        val attempts = AtomicInteger(0)
        val server = startLoopbackServer { exchange ->
            val attempt = attempts.incrementAndGet()
            if (attempt == 1) {
                // Simulate voiceclone server hang longer than 4s watchdog
                try {
                    Thread.sleep(7_000L)
                } catch (_: InterruptedException) {
                }
            }
            val resp = """{"ok":true,"attempt":$attempt}""".toByteArray()
            exchange.sendResponseHeaders(200, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        try {
            val req = Request.Builder()
                .url("http://127.0.0.1:${server.address.port}/v1/chat/completions")
                .get()
                .build()
            val body = MimoCallRunner.executeWithRetry(
                client = testHttpClient,
                request = req,
                attemptTimeoutMs = 4_000L,
                maxRetries = 1,
                retryDelayMs = 50L,
            ) { it.body.string() }
            assertEquals(2, attempts.get())
            assertTrue(body.contains("\"attempt\":2"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `MimoCallRunner respects external coroutine cancellation without retrying and sanitizes 401`() = runBlocking {
        val attempts = AtomicInteger(0)
        val server = startLoopbackServer { exchange ->
            attempts.incrementAndGet()
            if (exchange.requestURI.path.endsWith("/hang")) {
                try {
                    Thread.sleep(6_000L)
                } catch (_: InterruptedException) {
                }
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            } else {
                val err = """{"error":"invalid token tp-leaked123456 Bearer sk-leaked654321"}""".toByteArray()
                exchange.sendResponseHeaders(401, err.size.toLong())
                exchange.responseBody.use { it.write(err) }
            }
        }
        try {
            val hangReq = Request.Builder()
                .url("http://127.0.0.1:${server.address.port}/hang")
                .get()
                .build()
            var cancelled = false
            val job = launch {
                try {
                    MimoCallRunner.executeWithRetry(
                        client = testHttpClient,
                        request = hangReq,
                        attemptTimeoutMs = 4_000L,
                        maxRetries = 1,
                    ) { it.body.string() }
                } catch (_: CancellationException) {
                    cancelled = true
                }
            }
            delay(150L)
            job.cancel()
            job.join()
            assertTrue(cancelled)
            assertEquals("User cancellation must not retry", 1, attempts.get())

            attempts.set(0)
            val authReq = Request.Builder()
                .url("http://127.0.0.1:${server.address.port}/auth")
                .get()
                .build()
            try {
                MimoCallRunner.executeWithRetry(
                    client = testHttpClient,
                    request = authReq,
                    attemptTimeoutMs = 4_000L,
                    maxRetries = 1,
                ) { it.body.string() }
                fail("Expected MimoRequestException for HTTP 401")
            } catch (e: MimoRequestException) {
                assertEquals(MimoFailureKind.AUTH, e.kind)
                assertEquals("HTTP 401 must not retry", 1, attempts.get())
                assertFalse(e.message.orEmpty().contains("tp-leaked123456"))
                assertFalse(e.message.orEmpty().contains("sk-leaked654321"))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `MimoCloudTtsProvider supports voiceclone on wifi and downgrades smoothly on cellular or missing file`() = runBlocking {
        val sampleMp3 = buildSyntheticMpeg2Mp3(frameCount = 50)
        val refFile = File(tempFolder.root, "hero.mp3").apply { writeBytes(sampleMp3) }
        val capturedAuthHeaders = CopyOnWriteArrayList<String>()
        val capturedApiKeyHeaders = CopyOnWriteArrayList<String?>()
        val capturedBodies = CopyOnWriteArrayList<String>()

        val server = startLoopbackServer { exchange ->
            capturedAuthHeaders += exchange.requestHeaders.getFirst("Authorization").orEmpty()
            capturedApiKeyHeaders += exchange.requestHeaders.getFirst("api-key")
            capturedBodies += exchange.requestBody.bufferedReader().readText()
            val responseJson = """{"choices":[{"message":{"audio":{"data":"${MimoProtocolHelper.encodeBase64(sampleMp3)}"}}}]}"""
                .toByteArray()
            exchange.sendResponseHeaders(200, responseJson.size.toLong())
            exchange.responseBody.use { it.write(responseJson) }
        }
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}/v1"
            val engine = CloudTtsEngine(
                id = "mimo-1",
                name = "MiMo",
                provider = CloudTtsProviderType.Mimo,
                baseUrl = baseUrl,
                apiKey = "tp-fake-key-0001",
                model = MimoProtocolHelper.MODEL_TTS_PRESET,
                optionsJson = MimoTtsOptions.toJson(MimoTtsOptions(allowCellularVoiceClone = false)),
            )

            // 1. Wi-Fi -> uses voiceclone with stream:false + mp3 + data:audio/mpeg;base64,...
            var cellular = false
            val provider = MimoCloudTtsProvider(
                httpClientProvider = { testHttpClient },
                isCellularNetwork = { cellular },
            )
            val cloneRequest = CloudTtsSynthesisRequest(
                text = "风雪夜归人。",
                voiceId = "clone:hero-01",
                mimoMode = CloudTtsVoiceConfig.MIMO_MODE_VOICE_CLONE,
                referenceAudioPath = refFile.absolutePath,
                fallbackPresetVoice = "白桦",
                directorInstruction = "低沉克制，语速稍慢",
                audioTags = listOf("[叹气]", "[非法标签]"),
            )
            val wifiAudio = provider.synthesizeSuspend(engine, cloneRequest)
            assertEquals("mp3", wifiAudio.format)
            assertArrayEquals(sampleMp3, wifiAudio.bytes)

            assertEquals("Bearer tp-fake-key-0001", capturedAuthHeaders[0])
            assertNull("Legacy api-key header must not be sent", capturedApiKeyHeaders[0])
            val wifiJson = JsonParser.parseString(capturedBodies[0]).asJsonObject
            assertEquals(MimoProtocolHelper.MODEL_TTS_VOICE_CLONE, wifiJson.get("model").asString)
            assertFalse(wifiJson.get("stream").asBoolean)
            val wifiAudioObj = wifiJson.getAsJsonObject("audio")
            assertEquals("mp3", wifiAudioObj.get("format").asString)
            assertTrue(wifiAudioObj.get("voice").asString.startsWith("data:audio/mpeg;base64,"))
            val wifiMessages = wifiJson.getAsJsonArray("messages")
            assertEquals("user", wifiMessages[0].asJsonObject.get("role").asString)
            assertFalse(wifiMessages[0].asJsonObject.get("content").asString.contains("语速"))
            assertEquals("[叹气]风雪夜归人。", wifiMessages[1].asJsonObject.get("content").asString)

            // 2. Cellular with allowCellularVoiceClone=false -> downgrades to preset fallback voice
            cellular = true
            provider.synthesizeSuspend(engine, cloneRequest)
            val cellularJson = JsonParser.parseString(capturedBodies[1]).asJsonObject
            assertEquals(MimoProtocolHelper.MODEL_TTS_PRESET, cellularJson.get("model").asString)
            assertFalse(cellularJson.get("stream").asBoolean)
            assertEquals("白桦", cellularJson.getAsJsonObject("audio").get("voice").asString)

            // 3. Missing reference file on Wi-Fi -> also downgrades cleanly to preset fallback voice
            cellular = false
            provider.synthesizeSuspend(engine, cloneRequest.copy(referenceAudioPath = File(tempFolder.root, "missing.mp3").absolutePath))
            val missingJson = JsonParser.parseString(capturedBodies[2]).asJsonObject
            assertEquals(MimoProtocolHelper.MODEL_TTS_PRESET, missingJson.get("model").asString)
            assertEquals("白桦", missingJson.getAsJsonObject("audio").get("voice").asString)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `MimoVoiceDesignClient omits audio voice strips tags and promotes locked sample with sha256`() = runBlocking {
        val sampleMp3 = buildSyntheticMpeg2Mp3(frameCount = 420) // > 9s -> must be trimmed
        val capturedBodies = CopyOnWriteArrayList<String>()
        val server = startLoopbackServer { exchange ->
            capturedBodies += exchange.requestBody.bufferedReader().readText()
            val responseJson = """{"choices":[{"message":{"audio":{"data":"${MimoProtocolHelper.encodeBase64(sampleMp3)}"}}}]}"""
                .toByteArray()
            exchange.sendResponseHeaders(200, responseJson.size.toLong())
            exchange.responseBody.use { it.write(responseJson) }
        }
        try {
            val storageRoot = tempFolder.newFolder("files")
            val client = MimoVoiceDesignClient(
                filesDirProvider = { storageRoot },
                httpClient = testHttpClient,
            )
            val engine = CloudTtsEngine(
                id = "mimo-vd",
                name = "MiMo",
                provider = CloudTtsProviderType.Mimo,
                baseUrl = "http://127.0.0.1:${server.address.port}/v1",
                apiKey = "tp-fake-vd-0001",
            )
            val designed = client.designVoiceSample(
                engine = engine,
                voicePrompt = "冷峻青年男声，语速偏快，音色偏低",
                auditionText = "[轻笑]夜深风雪大，先坐下喝口热茶吧。",
            )
            assertTrue(designed.trimmedToLimit)
            assertTrue(designed.durationMs <= MimoProtocolHelper.MAX_REFERENCE_AUDIO_MS)
            assertEquals(MimoProtocolHelper.sha256Hex(designed.mp3Bytes), designed.sha256)

            val payload = JsonParser.parseString(capturedBodies.single()).asJsonObject
            assertEquals(MimoProtocolHelper.MODEL_TTS_VOICE_DESIGN, payload.get("model").asString)
            assertFalse(payload.get("stream").asBoolean)
            val audioObj = payload.getAsJsonObject("audio")
            assertEquals("mp3", audioObj.get("format").asString)
            assertFalse("voicedesign must NEVER pass audio.voice", audioObj.has("voice"))
            val messages = payload.getAsJsonArray("messages")
            assertFalse(messages[0].asJsonObject.get("content").asString.contains("语速"))
            assertEquals("夜深风雪大，先坐下喝口热茶吧。", messages[1].asJsonObject.get("content").asString)

            val candidate = client.saveCandidateMp3("book://test", "林风", "cand1", designed.mp3Bytes)
            assertTrue(candidate.file.isFile)
            val locked = client.promoteToLockedSample("book://test", "林风", candidate.file)
            assertTrue(locked.file.isFile)
            assertTrue(locked.filePath.contains("voice_clones"))
            assertEquals(designed.sha256, locked.sha256)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `Bug 2 fix keeps emotion on runtime fallback voice and directorInstruction suppresses English thought boilerplate`() = runBlocking {
        val cue = ReadAloudPlaybackCue(
            text = "太好了！",
            chapterStart = 0,
            chapterEnd = 4,
            paragraphIndex = 0,
            voice = null,
            fallbackVoices = emptyList(),
            roleType = SpeechRoleType.Thought,
            characterId = null,
            emotion = "cheerful",
        )
        val routed = SpeechVoiceRouter.route(
            cue = cue,
            supportedEngineTypes = setOf(ReadAloudVoice.ENGINE_CLOUD),
            defaultRoute = SpeechEngineRoute(ReadAloudVoice.ENGINE_CLOUD, "mimo-1", "冰糖"),
        )
        val fallbackVoice = requireNotNull(routed.voice)
        assertEquals(
            "Fallback voice must leave emotionCatalogJson blank rather than hardcoding []",
            "",
            fallbackVoice.emotionCatalogJson,
        )

        val capturedRequests = mutableListOf<CloudTtsSynthesisRequest>()
        val fakeProvider = object : CloudTtsProvider {
            override val type = CloudTtsProviderType.Mimo
            override fun fetchVoices(engine: CloudTtsEngine): List<CloudTtsVoiceDescriptor> =
                MimoProtocolHelper.OFFICIAL_PRESET_VOICE_DESCRIPTORS

            override fun synthesize(engine: CloudTtsEngine, request: CloudTtsSynthesisRequest): CloudTtsAudio {
                capturedRequests += request
                return CloudTtsAudio(byteArrayOf(1, 2, 3, 4), "mp3", 24_000)
            }
        }
        val engine = CloudTtsEngine(
            id = "mimo-1",
            name = "MiMo",
            provider = CloudTtsProviderType.Mimo,
            apiKey = "tp-fake-0001",
            model = MimoProtocolHelper.MODEL_TTS_PRESET,
        )
        val fakeGateway = object : CloudTtsEngineGateway {
            override fun observeAll(): Flow<List<CloudTtsEngine>> = MutableStateFlow(listOf(engine))
            override suspend fun getAll(): List<CloudTtsEngine> = listOf(engine)
            override suspend fun get(id: String): CloudTtsEngine? = engine.takeIf { it.id == id }
            override suspend fun upsert(engine: CloudTtsEngine) = Unit
            override suspend fun delete(engine: CloudTtsEngine) = Unit
        }
        val synthesizer = CloudTtsAudioSynthesizer(
            engineGateway = fakeGateway,
            registry = CloudTtsProviderRegistry(listOf(fakeProvider)),
        )

        val out1 = File(tempFolder.root, "out1.mp3")
        assertTrue(
            synthesizer.synthesize(
                voice = fallbackVoice,
                text = "太好了！",
                output = out1,
                styleOverride = "cheerful",
                roleType = SpeechRoleType.Thought,
            )
        )
        assertEquals("开心", capturedRequests[0].style)

        val out2 = File(tempFolder.root, "out2.mp3")
        assertTrue(
            synthesizer.synthesize(
                voice = fallbackVoice,
                text = "这事恐怕不简单。",
                output = out2,
                styleOverride = "calm",
                roleType = SpeechRoleType.Thought,
                directorInstruction = "压低声线内心暗自警惕",
                audioTags = listOf("[吸气]"),
            )
        )
        assertEquals("压低声线内心暗自警惕", capturedRequests[1].directorInstruction)
        assertFalse(
            "English internal-monologue boilerplate must not mix with Chinese directorInstruction",
            capturedRequests[1].instructions.contains("internal-monologue"),
        )
        assertEquals(listOf("[吸气]"), capturedRequests[1].audioTags)

        // CloudTtsVoiceConfig backward compatibility check
        val legacy = GSON.fromJson("""{"speed":1.0}""", CloudTtsVoiceConfig::class.java)
        assertNull(legacy.mimoMode)
        assertNull(legacy.referenceAudioPath)
        assertNull(legacy.referenceAudioSha256)
        assertNull(legacy.voiceDesignPrompt)
        assertNull(legacy.fallbackPresetVoice)
    }

    private fun startLoopbackServer(
        handler: (com.sun.net.httpserver.HttpExchange) -> Unit,
    ): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange -> handler(exchange) }
        executor = java.util.concurrent.Executors.newCachedThreadPool()
        start()
    }

    /**
     * 构造合法的 MPEG2 Layer III 24kHz 48kbps 单声道 MP3 帧流（每帧 144 字节 = 576 samples = 24ms）。
     */
    private fun buildSyntheticMpeg2Mp3(
        frameCount: Int,
        includeId3v2: Boolean = false,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        if (includeId3v2) {
            // Minimal 10-byte ID3v2.3 header with 0 payload size
            out.write(byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0, 0, 0, 0, 0))
        }
        val frame = ByteArray(144)
        // 0xFF 0xF3: sync(11) + MPEG2(10) + LayerIII(01) + noCRC(1)
        // 0x64: bitrateIdx=6 (48kbps) + sampleRateIdx=1 (24000Hz) + padding=0 + priv=0
        // 0xC0: mono (11)
        frame[0] = 0xFF.toByte()
        frame[1] = 0xF3.toByte()
        frame[2] = 0x64.toByte()
        frame[3] = 0xC0.toByte()
        repeat(frameCount) {
            out.write(frame)
        }
        return out.toByteArray()
    }
}
