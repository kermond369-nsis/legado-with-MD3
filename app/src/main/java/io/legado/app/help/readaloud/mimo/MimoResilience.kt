package io.legado.app.help.readaloud.mimo

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class MimoFailureKind {
    AUTH,
    BAD_REQUEST,
    RATE_LIMIT,
    SERVER,
    TIMEOUT,
    NETWORK,
    CIRCUIT_OPEN,
    EMPTY_AUDIO,
}

class MimoRequestException(
    val kind: MimoFailureKind,
    val httpCode: Int? = null,
    message: String,
    cause: Throwable? = null,
) : IOException(ErrorSanitizer.sanitize(message), cause) {

    val isRetryable: Boolean
        get() = kind == MimoFailureKind.TIMEOUT ||
            kind == MimoFailureKind.NETWORK ||
            kind == MimoFailureKind.SERVER ||
            kind == MimoFailureKind.RATE_LIMIT ||
            kind == MimoFailureKind.EMPTY_AUDIO

    val tripsWeakNetworkBreaker: Boolean
        get() = kind == MimoFailureKind.TIMEOUT ||
            kind == MimoFailureKind.NETWORK ||
            kind == MimoFailureKind.SERVER
}

enum class MimoBreakerState {
    CLOSED,
    OPEN,
    HALF_OPEN,
}

/**
 * 弱网熔断器：连续 [failureThreshold] 次超时/网络/服务端失败 → 进入 [cooldownMs] 冷却（默认 15s）
 * → 冷却到期后进入半开态允许单次探测，探测成功即恢复，失败立即重开冷却。
 */
class MimoWeakNetworkBreaker(
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var state: MimoBreakerState = MimoBreakerState.CLOSED
    private var consecutiveFailures: Int = 0
    private var openedAtMs: Long = 0L
    private var probeInFlight: Boolean = false

    fun currentState(): MimoBreakerState = synchronized(lock) {
        if (state == MimoBreakerState.OPEN && clockMs() - openedAtMs >= cooldownMs) {
            MimoBreakerState.HALF_OPEN
        } else {
            state
        }
    }

    fun allowRequest(): Boolean = synchronized(lock) {
        val now = clockMs()
        when (state) {
            MimoBreakerState.CLOSED -> true
            MimoBreakerState.OPEN -> {
                if (now - openedAtMs >= cooldownMs) {
                    state = MimoBreakerState.HALF_OPEN
                    probeInFlight = true
                    true
                } else {
                    false
                }
            }
            MimoBreakerState.HALF_OPEN -> {
                if (probeInFlight) {
                    false
                } else {
                    probeInFlight = true
                    true
                }
            }
        }
    }

    fun recordSuccess() = synchronized(lock) {
        state = MimoBreakerState.CLOSED
        consecutiveFailures = 0
        openedAtMs = 0L
        probeInFlight = false
    }

    fun recordFailure(countsForBreaker: Boolean = true) = synchronized(lock) {
        probeInFlight = false
        if (!countsForBreaker) {
            if (state == MimoBreakerState.HALF_OPEN) {
                state = MimoBreakerState.CLOSED
                consecutiveFailures = 0
                openedAtMs = 0L
            }
            return@synchronized
        }
        val now = clockMs()
        if (state == MimoBreakerState.HALF_OPEN) {
            state = MimoBreakerState.OPEN
            openedAtMs = now
            consecutiveFailures = failureThreshold
            return@synchronized
        }
        consecutiveFailures++
        if (consecutiveFailures >= failureThreshold) {
            state = MimoBreakerState.OPEN
            openedAtMs = now
        }
    }

    fun cancelProbe() = synchronized(lock) {
        probeInFlight = false
    }

    fun remainingCooldownMs(): Long = synchronized(lock) {
        if (state != MimoBreakerState.OPEN) return@synchronized 0L
        (cooldownMs - (clockMs() - openedAtMs)).coerceAtLeast(0L)
    }

    fun reset() = synchronized(lock) {
        state = MimoBreakerState.CLOSED
        consecutiveFailures = 0
        openedAtMs = 0L
        probeInFlight = false
    }

    companion object {
        const val DEFAULT_FAILURE_THRESHOLD = 2
        const val DEFAULT_COOLDOWN_MS = 15_000L
    }
}

/**
 * 协程令牌桶限流器（默认 50 RPM），支持并发预取与取消感知，防止触碰 MiMo RPM 限制。
 */
class MimoRateLimiter(
    maxRpm: Int = MimoTtsOptions.DEFAULT_MAX_RPM,
    burstCapacity: Int? = null,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) {
    private val mutex = Mutex()
    private var rpm: Int = maxRpm.coerceIn(MimoTtsOptions.MIN_MAX_RPM, MimoTtsOptions.MAX_MAX_RPM)
    private var capacity: Double = (burstCapacity ?: defaultBurstFor(rpm)).coerceAtLeast(1).toDouble()
    private var tokens: Double = capacity
    private var lastRefillMs: Long = clockMs()

    private fun defaultBurstFor(currentRpm: Int): Int =
        (currentRpm / 5).coerceIn(2, 10)

    suspend fun updateMaxRpm(newMaxRpm: Int) {
        val clamped = newMaxRpm.coerceIn(MimoTtsOptions.MIN_MAX_RPM, MimoTtsOptions.MAX_MAX_RPM)
        mutex.withLock {
            refillLocked(clockMs())
            rpm = clamped
            capacity = defaultBurstFor(clamped).toDouble()
            if (tokens > capacity) tokens = capacity
        }
    }

    suspend fun acquire() {
        while (true) {
            currentCoroutineContext().ensureActive()
            val waitMs = mutex.withLock {
                val now = clockMs()
                refillLocked(now)
                if (tokens >= 1.0) {
                    tokens -= 1.0
                    0L
                } else {
                    val tokensPerMs = rpm.toDouble() / 60_000.0
                    val deficit = 1.0 - tokens
                    kotlin.math.ceil(deficit / tokensPerMs).toLong().coerceAtLeast(1L)
                }
            }
            if (waitMs <= 0L) return
            delayFn(waitMs)
        }
    }

    private fun refillLocked(nowMs: Long) {
        val elapsed = (nowMs - lastRefillMs).coerceAtLeast(0L)
        if (elapsed > 0L) {
            val added = elapsed.toDouble() * (rpm.toDouble() / 60_000.0)
            tokens = (tokens + added).coerceAtMost(capacity)
            lastRefillMs = nowMs
        }
    }
}

/**
 * 协程原生 OkHttp 请求执行器：
 * - 基于 [suspendCancellableCoroutine] + `invokeOnCancellation { call.cancel() }` 瞬时断连；
 * - 单次硬超时看门狗（默认 9s，对抗 voiceclone 偶发 64–89s 服务端卡死）；
 * - 超时/网络/5xx/429 自动重试（默认 1 次），用户主动取消永不重试。
 */
object MimoCallRunner {

    fun clientForAttemptTimeout(base: OkHttpClient, attemptTimeoutMs: Long): OkHttpClient {
        val clamped = MimoTtsOptions.clampAttemptTimeoutMs(attemptTimeoutMs)
        val connectMs = minOf(clamped, 5_000L)
        return base.newBuilder()
            .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
            .writeTimeout(clamped, TimeUnit.MILLISECONDS)
            .readTimeout(clamped, TimeUnit.MILLISECONDS)
            .callTimeout(clamped, TimeUnit.MILLISECONDS)
            .build()
    }

    suspend fun <T> executeWithRetry(
        client: OkHttpClient,
        request: Request,
        attemptTimeoutMs: Long = MimoTtsOptions.DEFAULT_ATTEMPT_TIMEOUT_MS,
        maxRetries: Int = MimoTtsOptions.DEFAULT_MAX_RETRIES,
        retryDelayMs: Long = 200L,
        parseResponse: (Response) -> T,
    ): T {
        val clampedTimeout = MimoTtsOptions.clampAttemptTimeoutMs(attemptTimeoutMs)
        val retries = maxRetries.coerceIn(MimoTtsOptions.MIN_MAX_RETRIES, MimoTtsOptions.MAX_MAX_RETRIES)
        val attemptClient = clientForAttemptTimeout(client, clampedTimeout)
        var lastError: MimoRequestException? = null

        for (attempt in 0..retries) {
            currentCoroutineContext().ensureActive()
            try {
                return executeSingleAttempt(
                    client = attemptClient,
                    request = request,
                    attemptTimeoutMs = clampedTimeout,
                    parseResponse = parseResponse,
                )
            } catch (e: TimeoutCancellationException) {
                // 区分外层协程被取消 vs 本次单次硬超时看门狗触发
                currentCoroutineContext().ensureActive()
                val timeoutError = MimoRequestException(
                    kind = MimoFailureKind.TIMEOUT,
                    message = "MiMo 请求超时（${clampedTimeout / 1_000L}s 无完整响应）",
                    cause = e,
                )
                lastError = timeoutError
                if (attempt < retries) {
                    if (retryDelayMs > 0L) delay(retryDelayMs)
                    continue
                }
                throw timeoutError
            } catch (e: CancellationException) {
                throw e
            } catch (e: MimoRequestException) {
                lastError = e
                if (attempt < retries && e.isRetryable) {
                    if (retryDelayMs > 0L) delay(retryDelayMs)
                    continue
                }
                throw e
            }
        }
        throw lastError ?: MimoRequestException(
            kind = MimoFailureKind.NETWORK,
            message = "MiMo 请求失败",
        )
    }

    private suspend fun <T> executeSingleAttempt(
        client: OkHttpClient,
        request: Request,
        attemptTimeoutMs: Long,
        parseResponse: (Response) -> T,
    ): T = withTimeout(attemptTimeoutMs) {
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation {
                call.cancel()
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isActive) return
                    val isTimeout = e is InterruptedIOException
                    val kind = if (isTimeout) MimoFailureKind.TIMEOUT else MimoFailureKind.NETWORK
                    val detail = ErrorSanitizer.sanitize(e.message ?: e.javaClass.simpleName)
                    continuation.resumeWithException(
                        MimoRequestException(
                            kind = kind,
                            message = if (isTimeout) "MiMo 网络超时：$detail" else "MiMo 网络错误：$detail",
                            cause = e,
                        )
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use { resp ->
                            if (!continuation.isActive) return
                            if (!resp.isSuccessful) {
                                val rawBody = runCatching { resp.body.string() }.getOrDefault("")
                                val sanitized = ErrorSanitizer.sanitize(rawBody)
                                val suffix = sanitized.takeIf(String::isNotBlank)?.let { "：$it" }.orEmpty()
                                continuation.resumeWithException(
                                    MimoRequestException(
                                        kind = failureKindForHttpCode(resp.code),
                                        httpCode = resp.code,
                                        message = "MiMo TTS 请求失败：HTTP ${resp.code}$suffix",
                                    )
                                )
                                return
                            }
                            val result = parseResponse(resp)
                            if (continuation.isActive) {
                                continuation.resume(result)
                            }
                        }
                    } catch (e: CancellationException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(e)
                        }
                    } catch (e: MimoRequestException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(e)
                        }
                    } catch (t: Throwable) {
                        if (!continuation.isActive) return
                        val isTimeout = t is InterruptedIOException
                        val kind = when {
                            isTimeout -> MimoFailureKind.TIMEOUT
                            t is IOException -> MimoFailureKind.NETWORK
                            else -> MimoFailureKind.EMPTY_AUDIO
                        }
                        val detail = ErrorSanitizer.sanitize(t.message ?: t.javaClass.simpleName)
                        continuation.resumeWithException(
                            MimoRequestException(
                                kind = kind,
                                message = "MiMo 响应解析失败：$detail",
                                cause = t,
                            )
                        )
                    }
                }
            })
        }
    }

    fun failureKindForHttpCode(code: Int): MimoFailureKind = when {
        code == 401 || code == 403 -> MimoFailureKind.AUTH
        code == 429 -> MimoFailureKind.RATE_LIMIT
        code >= 500 -> MimoFailureKind.SERVER
        else -> MimoFailureKind.BAD_REQUEST
    }
}

/** 进程内按引擎 ID 共享的弱网熔断器与令牌桶限流器注册中心。 */
object MimoResilienceHub {
    private val breakers = ConcurrentHashMap<String, MimoWeakNetworkBreaker>()
    private val limiters = ConcurrentHashMap<String, MimoRateLimiter>()

    fun breakerFor(engineId: String): MimoWeakNetworkBreaker =
        breakers.computeIfAbsent(engineId.ifBlank { "default" }) { MimoWeakNetworkBreaker() }

    fun rateLimiterFor(engineId: String, maxRpm: Int): MimoRateLimiter =
        limiters.computeIfAbsent(engineId.ifBlank { "default" }) { MimoRateLimiter(maxRpm = maxRpm) }

    fun resetAll() {
        breakers.values.forEach(MimoWeakNetworkBreaker::reset)
        breakers.clear()
        limiters.clear()
    }
}
