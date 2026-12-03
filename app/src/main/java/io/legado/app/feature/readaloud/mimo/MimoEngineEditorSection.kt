package io.legado.app.feature.readaloud.mimo

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.legado.app.help.readaloud.mimo.MimoKeyKind
import io.legado.app.help.readaloud.mimo.MimoProtocolHelper
import io.legado.app.help.readaloud.mimo.MimoTransportMode
import io.legado.app.help.readaloud.mimo.MimoTtsOptions
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.widget.components.card.NormalCard
import io.legado.app.ui.widget.components.card.TextCard
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.settingItem.TinyDropdownSettingItem
import io.legado.app.ui.widget.components.settingItem.TinySliderSettingItem
import io.legado.app.ui.widget.components.settingItem.TinySwitchSettingItem
import io.legado.app.ui.widget.components.text.AppText
import kotlin.math.roundToInt

internal data class MimoRouteDisplaySummary(
    val routeBadge: String,
    val routeSummary: String,
    val warningMessage: String? = null,
    val errorMessage: String? = null,
)

internal fun describeMimoRoute(
    apiKey: String,
    baseUrl: String,
    options: MimoTtsOptions,
): MimoRouteDisplaySummary {
    val resolution = MimoProtocolHelper.resolveEndpoint(
        apiKey = apiKey,
        configuredBaseUrl = baseUrl,
        keyKindOption = options.resolvedKeyKind,
        autoCorrectOfficialHost = true,
    )
    val strippedHost = resolution.baseUrl
        .removePrefix("https://")
        .removePrefix("http://")
        .trimEnd('/')
    val (badge, summary) = when (resolution.detectedKeyKind) {
        MimoKeyKind.TOKEN_PLAN -> {
            "Token Plan" to "Token Plan (tp-/ttp-) → $strippedHost"
        }
        MimoKeyKind.PAYG -> {
            "按量计费" to "按量计费 (sk-) → $strippedHost"
        }
        MimoKeyKind.AUTO -> {
            if (apiKey.isBlank()) {
                "自动识别" to "待输入密钥（tp-/ttp- → token-plan-cn.xiaomimimo.com/v1，sk- → api.xiaomimimo.com/v1）"
            } else {
                "默认路由" to "未识别前缀，当前路由 → $strippedHost"
            }
        }
    }
    return MimoRouteDisplaySummary(
        routeBadge = badge,
        routeSummary = summary,
        warningMessage = resolution.warning,
        errorMessage = resolution.mismatchError,
    )
}

internal fun updateMimoOptionsJson(
    currentJson: String,
    transform: (MimoTtsOptions) -> MimoTtsOptions,
): String {
    val current = MimoTtsOptions.parse(currentJson)
    return MimoTtsOptions.toJson(transform(current).normalized())
}

@Composable
fun MimoEngineEditorSection(
    apiKey: String,
    baseUrl: String,
    optionsJson: String,
    onOptionsJsonChange: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val options = remember(optionsJson) { MimoTtsOptions.parse(optionsJson) }
    val routeInfo = remember(apiKey, baseUrl, options) {
        describeMimoRoute(apiKey, baseUrl, options)
    }
    val transportEntries = remember {
        arrayOf(
            "非流式 MP3（推荐，~26MB/h）",
            "混合模式（首句流式 PCM + 后续 MP3）",
        )
    }
    val transportValues = remember {
        arrayOf(
            MimoTransportMode.MP3.storageValue,
            MimoTransportMode.HYBRID_FIRST_STREAM_PCM.storageValue,
        )
    }

    fun updateOptions(transform: (MimoTtsOptions) -> MimoTtsOptions) {
        onOptionsJsonChange(updateMimoOptionsJson(optionsJson, transform))
    }

    val timeoutSeconds = (options.attemptTimeoutMs / 1_000L)
        .coerceIn(
            MimoTtsOptions.MIN_ATTEMPT_TIMEOUT_MS / 1_000L,
            MimoTtsOptions.MAX_ATTEMPT_TIMEOUT_MS / 1_000L,
        )
        .toFloat()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AppText(
            text = "MiMo 专属配置",
            style = LegadoTheme.typography.labelMediumEmphasized,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
        )

        NormalCard(
            modifier = Modifier.fillMaxWidth(),
            containerColor = if (routeInfo.errorMessage != null) {
                LegadoTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
            } else {
                LegadoTheme.colorScheme.surfaceContainerLow
            },
            border = if (routeInfo.errorMessage != null) {
                BorderStroke(1.dp, LegadoTheme.colorScheme.error.copy(alpha = 0.4f))
            } else {
                null
            },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppIcon(
                            imageVector = Icons.Default.Cloud,
                            contentDescription = null,
                            tint = LegadoTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp),
                        )
                        AppText(
                            text = "实时端点路由",
                            style = LegadoTheme.typography.titleSmall,
                        )
                    }
                    TextCard(
                        text = routeInfo.routeBadge,
                        backgroundColor = if (routeInfo.errorMessage != null) {
                            LegadoTheme.colorScheme.errorContainer
                        } else {
                            LegadoTheme.colorScheme.primaryContainer
                        },
                        contentColor = if (routeInfo.errorMessage != null) {
                            LegadoTheme.colorScheme.onErrorContainer
                        } else {
                            LegadoTheme.colorScheme.onPrimaryContainer
                        },
                    )
                }

                AppText(
                    text = routeInfo.routeSummary,
                    style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.onSurface,
                )

                routeInfo.errorMessage?.let { errorMsg ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        AppIcon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = LegadoTheme.colorScheme.error,
                            modifier = Modifier.size(14.dp),
                        )
                        AppText(
                            text = errorMsg,
                            style = LegadoTheme.typography.labelSmall,
                            color = LegadoTheme.colorScheme.error,
                        )
                    }
                }

                routeInfo.warningMessage?.let { warnMsg ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        AppIcon(
                            imageVector = Icons.Default.Info,
                            contentDescription = null,
                            tint = LegadoTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp),
                        )
                        AppText(
                            text = warnMsg,
                            style = LegadoTheme.typography.labelSmall,
                            color = LegadoTheme.colorScheme.primary,
                        )
                    }
                }

                AppText(
                    text = "安全提示：密钥在本地加密存储，统一走 Authorization: Bearer；错误日志自动脱敏，禁止将 tp-/ttp- 与 sk- 端点混用。",
                    style = LegadoTheme.typography.labelSmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        TinyDropdownSettingItem(
            title = "传输策略",
            description = "角色克隆与造音色固定使用非流式 MP3",
            selectedValue = options.resolvedTransportMode.storageValue,
            displayEntries = transportEntries,
            entryValues = transportValues,
            onValueChange = { selected ->
                val mode = MimoTransportMode.fromStorage(selected)
                updateOptions { it.copy(transportMode = mode.storageValue) }
            },
        )

        TinySliderSettingItem(
            title = "单次请求超时",
            description = "应对 voiceclone 偶发长尾卡死（超时自动取消并重试）",
            value = timeoutSeconds,
            valueRange = 4f..25f,
            steps = 20,
            stepSize = 1f,
            valueFormat = { "${it.roundToInt()}s" },
            onValueChange = { seconds ->
                val timeoutMs = MimoTtsOptions.clampAttemptTimeoutMs(seconds.roundToInt() * 1_000L)
                updateOptions { it.copy(attemptTimeoutMs = timeoutMs) }
            },
        )

        TinySwitchSettingItem(
            title = "仅 Wi-Fi 启用角色克隆音色",
            description = "移动网络下自动回落预置音色以控制流量消耗",
            checked = !options.allowCellularVoiceClone,
            onCheckedChange = { wifiOnly ->
                updateOptions { it.copy(allowCellularVoiceClone = !wifiOnly) }
            },
        )

        TinySwitchSettingItem(
            title = "弱网自动回落系统 TTS 兜底",
            description = "云端超时或触发熔断时，单句改用系统朗读不中断播放",
            checked = options.fallbackToSystemTts,
            onCheckedChange = { enabled ->
                updateOptions { it.copy(fallbackToSystemTts = enabled) }
            },
        )

        TinySwitchSettingItem(
            title = "AI 整章导演剧本模式",
            description = "后台分析整章角色、情绪与表演指令，0ms 规则起播后热切换",
            checked = options.directorModeEnabled,
            onCheckedChange = { enabled ->
                updateOptions { it.copy(directorModeEnabled = enabled) }
            },
        )

        TinySwitchSettingItem(
            title = "核心角色自动造音色锁盘",
            description = "为高频核心角色后台自动调用 voicedesign 择优锁盘",
            checked = options.autoVoiceDesignEnabled,
            onCheckedChange = { enabled ->
                updateOptions { it.copy(autoVoiceDesignEnabled = enabled) }
            },
        )
    }
}
