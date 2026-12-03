package io.legado.app.feature.readaloud.mimo

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.legado.app.domain.model.readaloud.mimo.MimoDirectorStatus
import io.legado.app.domain.model.readaloud.mimo.VoiceDesignStatus
import io.legado.app.ui.theme.LegadoTheme
import io.legado.app.ui.theme.adaptiveContentPadding
import io.legado.app.ui.widget.components.AppScaffold
import io.legado.app.ui.widget.components.AppTextField
import io.legado.app.ui.widget.components.button.series.MediumOutlinedButton
import io.legado.app.ui.widget.components.button.series.MediumTonalButton
import io.legado.app.ui.widget.components.button.series.SmallOutlinedButton
import io.legado.app.ui.widget.components.button.series.SmallTonalButton
import io.legado.app.ui.widget.components.card.GlassCard
import io.legado.app.ui.widget.components.card.NormalCard
import io.legado.app.ui.widget.components.card.TextCard
import io.legado.app.ui.widget.components.icon.AppIcon
import io.legado.app.ui.widget.components.text.AppText
import io.legado.app.ui.widget.components.topbar.GlassMediumFlexibleTopAppBar
import io.legado.app.ui.widget.components.topbar.GlassTopAppBarDefaults
import io.legado.app.ui.widget.components.topbar.TopBarActionButton
import io.legado.app.ui.widget.components.topbar.TopBarNavigationButton
import io.legado.app.utils.toastOnUi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import java.util.Locale

private const val LOCKED_SAMPLE_PLAYBACK_PREFIX = "locked:"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MimoVoiceStudioScreen(
    state: MimoVoiceStudioUiState,
    onIntent: (MimoVoiceStudioIntent) -> Unit,
    effects: Flow<MimoVoiceStudioEffect>,
    onBack: () -> Unit,
    onOpenCloudTtsSettings: () -> Unit,
) {
    val context = LocalContext.current
    val scrollBehavior = GlassTopAppBarDefaults.defaultScrollBehavior()

    LaunchedEffect(effects) {
        effects.collectLatest { effect ->
            when (effect) {
                is MimoVoiceStudioEffect.ShowToast -> context.toastOnUi(effect.message)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose { onIntent(MimoVoiceStudioIntent.StopPlayback) }
    }

    AppScaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            GlassMediumFlexibleTopAppBar(
                title = "MiMo AI 导演与角色造音色",
                subtitle = state.bookName.takeIf { it.isNotBlank() },
                navigationIcon = { TopBarNavigationButton(onClick = onBack) },
                actions = {
                    TopBarActionButton(
                        imageVector = Icons.Default.Tune,
                        contentDescription = "管理云端朗读引擎",
                        onClick = onOpenCloudTtsSettings,
                    )
                    TopBarActionButton(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "刷新角色与剧本状态",
                        onClick = { onIntent(MimoVoiceStudioIntent.Refresh) },
                    )
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { paddingValues ->
        if (state.isLoading && state.coreCharacters.isEmpty() && state.extraCharacters.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator()
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = adaptiveContentPadding(
                    top = paddingValues.calculateTopPadding() + 8.dp,
                    bottom = paddingValues.calculateBottomPadding() + 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "director_status") {
                    DirectorStatusCard(
                        state = state,
                        onIntent = onIntent,
                        onOpenCloudTtsSettings = onOpenCloudTtsSettings,
                    )
                }

                if (!state.hasMimoEngine) {
                    item(key = "mimo_engine_missing") {
                        MissingEngineCard(onOpenCloudTtsSettings = onOpenCloudTtsSettings)
                    }
                }

                item(key = "core_section_header") {
                    SectionHeader(
                        title = "核心角色 (${state.coreCharacters.size})",
                        subtitle = "支持音色白描、抽卡试听与 voiceclone 锁盘",
                    )
                }

                if (state.coreCharacters.isEmpty()) {
                    item(key = "core_empty") {
                        EmptyRolesCard(
                            hasMimoEngine = state.hasMimoEngine,
                            scanning = state.scanningOpeningChapters,
                            onScan = { onIntent(MimoVoiceStudioIntent.ScanOpeningChapters) },
                        )
                    }
                } else {
                    items(
                        items = state.coreCharacters,
                        key = { "core:${it.characterKey}" },
                    ) { role ->
                        RoleVoiceDesignCard(
                            role = role,
                            expanded = state.expandedCharacterKey == role.characterKey,
                            isDesigning = role.characterKey in state.designingCharacterKeys ||
                                role.status == VoiceDesignStatus.DESIGNING,
                            isBusy = role.characterKey in state.busyCharacterKeys,
                            playingCandidateId = state.playingCandidateId,
                            hasMimoEngine = state.hasMimoEngine,
                            onIntent = onIntent,
                        )
                    }
                }

                if (state.extraCharacters.isNotEmpty()) {
                    item(key = "extras_section_header") {
                        ExtrasSectionToggleCard(
                            count = state.extraCharacters.size,
                            expanded = state.extrasExpanded,
                            onToggle = { onIntent(MimoVoiceStudioIntent.ToggleExtrasSection) },
                        )
                    }

                    if (state.extrasExpanded) {
                        items(
                            items = state.extraCharacters,
                            key = { "extra:${it.characterKey}" },
                        ) { role ->
                            RoleVoiceDesignCard(
                                role = role,
                                expanded = state.expandedCharacterKey == role.characterKey,
                                isDesigning = role.characterKey in state.designingCharacterKeys ||
                                    role.status == VoiceDesignStatus.DESIGNING,
                                isBusy = role.characterKey in state.busyCharacterKeys,
                                playingCandidateId = state.playingCandidateId,
                                hasMimoEngine = state.hasMimoEngine,
                                onIntent = onIntent,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DirectorStatusCard(
    state: MimoVoiceStudioUiState,
    onIntent: (MimoVoiceStudioIntent) -> Unit,
    onOpenCloudTtsSettings: () -> Unit,
) {
    val badge = directorStatusBadge(state.directorStatus, state.currentChapterAnnotationCount)
    val chapterLine = buildString {
        append("当前章：第 ${state.currentChapterIndex + 1} 章")
        if (state.currentChapterTitle.isNotBlank()) {
            append(" · ")
            append(state.currentChapterTitle)
        }
    }
    val detailLine = when (val status = state.directorStatus) {
        MimoDirectorStatus.Idle -> {
            if (state.currentChapterAnnotationCount > 0) {
                "当前章已有 ${state.currentChapterAnnotationCount} 条 AI 导演表演标注，朗读时自动生效。"
            } else {
                "尚未生成当前章导演剧本；起播时会自动后台分析，也可立即手动触发。"
            }
        }
        is MimoDirectorStatus.AnalyzingChapter -> {
            val suffix = status.chapterTitle.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
            "正在分析第 ${status.chapterIndex + 1} 章$suffix 的台词、情绪与表演指令…"
        }
        is MimoDirectorStatus.CastingRole -> {
            "正在为「${status.characterName}」生成定制角色音色样本…"
        }
        is MimoDirectorStatus.Ready -> {
            "第 ${status.chapterIndex + 1} 章导演剧本已就绪，共 ${status.annotationCount} 条分段标注。"
        }
        is MimoDirectorStatus.Error -> {
            "上次分析出错：${status.message}"
        }
    }

    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = LegadoTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    AppIcon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        tint = LegadoTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    AppText(
                        text = "AI 导演进度",
                        style = LegadoTheme.typography.titleMedium,
                    )
                }
                TextCard(
                    text = badge.label,
                    backgroundColor = badge.containerColor,
                    contentColor = badge.contentColor,
                )
            }

            AppText(
                text = chapterLine,
                style = LegadoTheme.typography.labelMedium,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            AppText(
                text = detailLine,
                style = LegadoTheme.typography.bodySmall,
                color = if (state.directorStatus is MimoDirectorStatus.Error) {
                    LegadoTheme.colorScheme.error
                } else {
                    LegadoTheme.colorScheme.onSurfaceVariant
                },
            )

            if (state.hasMimoEngine && state.mimoEngineName.isNotBlank()) {
                AppText(
                    text = "当前 MiMo 引擎：${state.mimoEngineName}",
                    style = LegadoTheme.typography.labelSmall,
                    color = LegadoTheme.colorScheme.primary,
                )
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MediumTonalButton(
                    onClick = { onIntent(MimoVoiceStudioIntent.ScanOpeningChapters) },
                    enabled = !state.scanningOpeningChapters && !state.directingCurrentChapter,
                    icon = Icons.Default.AutoFixHigh,
                    text = if (state.scanningOpeningChapters) "扫描前 3 章中…" else "扫描前 3 章发现角色",
                    contentDescription = "扫描前 3 章发现角色",
                )
                MediumOutlinedButton(
                    onClick = { onIntent(MimoVoiceStudioIntent.DirectCurrentChapter) },
                    enabled = !state.directingCurrentChapter && !state.scanningOpeningChapters,
                    icon = Icons.Default.GraphicEq,
                    text = if (state.directingCurrentChapter) "导演生成中…" else "为当前章生成导演剧本",
                    contentDescription = "为当前章生成导演剧本",
                )
                if (!state.hasMimoEngine) {
                    SmallOutlinedButton(
                        onClick = onOpenCloudTtsSettings,
                        icon = Icons.Default.Tune,
                        text = "配置 MiMo 引擎",
                        contentDescription = "前往配置 MiMo 引擎",
                    )
                }
            }
        }
    }
}

@Composable
private fun MissingEngineCard(
    onOpenCloudTtsSettings: () -> Unit,
) {
    NormalCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = LegadoTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, LegadoTheme.colorScheme.error.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                tint = LegadoTheme.colorScheme.error,
                modifier = Modifier.size(20.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                AppText(
                    text = "尚未配置 Xiaomi MiMo 云引擎",
                    style = LegadoTheme.typography.titleSmall,
                    color = LegadoTheme.colorScheme.onErrorContainer,
                )
                AppText(
                    text = "需先在云端朗读引擎中添加 MiMo API Key，方可使用音色抽卡与声音克隆。",
                    style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.onErrorContainer,
                )
            }
            SmallTonalButton(
                onClick = onOpenCloudTtsSettings,
                text = "去配置",
                contentDescription = "前往配置 MiMo 引擎",
            )
        }
    }
}

@Composable
private fun SectionHeader(
    title: String,
    subtitle: String,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 2.dp, start = 4.dp, end = 4.dp)
            .semantics { heading() },
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        AppText(
            text = title,
            style = LegadoTheme.typography.titleSmall,
        )
        AppText(
            text = subtitle,
            style = LegadoTheme.typography.labelSmall,
            color = LegadoTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun EmptyRolesCard(
    hasMimoEngine: Boolean,
    scanning: Boolean,
    onScan: () -> Unit,
) {
    NormalCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = LegadoTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppText(
                text = "尚未发现角色档案",
                style = LegadoTheme.typography.titleSmall,
            )
            AppText(
                text = "点击「扫描前 3 章发现角色」或「为当前章生成导演剧本」，AI 会基于已缓存/本地正文自动提取核心角色并生成音色白描。",
                style = LegadoTheme.typography.bodySmall,
                color = LegadoTheme.colorScheme.onSurfaceVariant,
            )
            MediumTonalButton(
                onClick = onScan,
                enabled = !scanning && hasMimoEngine,
                icon = Icons.Default.AutoFixHigh,
                text = if (scanning) "正在扫描…" else "立即扫描前 3 章",
                contentDescription = "立即扫描前 3 章",
            )
        }
    }
}

@Composable
private fun ExtrasSectionToggleCard(
    count: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    NormalCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        onClick = onToggle,
        containerColor = LegadoTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                AppText(
                    text = "龙套角色池 ($count)",
                    style = LegadoTheme.typography.titleSmall,
                )
                AppText(
                    text = "默认使用预置音色节省配额；展开后可将任意龙套晋升为专属克隆音色。",
                    style = LegadoTheme.typography.labelSmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                )
            }
            AppIcon(
                imageVector = if (expanded) {
                    Icons.Default.KeyboardArrowUp
                } else {
                    Icons.Default.KeyboardArrowDown
                },
                contentDescription = if (expanded) "收起龙套角色列表" else "展开龙套角色列表",
                tint = LegadoTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoleVoiceDesignCard(
    role: MimoRoleCardUi,
    expanded: Boolean,
    isDesigning: Boolean,
    isBusy: Boolean,
    playingCandidateId: String?,
    hasMimoEngine: Boolean,
    onIntent: (MimoVoiceStudioIntent) -> Unit,
) {
    var promptDraft by remember(role.characterKey, role.voiceDesignPrompt) {
        mutableStateOf(role.voiceDesignPrompt)
    }
    val badge = roleStatusBadge(role, isDesigning)
    val metaLine = buildList {
        role.gender?.takeIf { it.isNotBlank() }?.let(::add)
        role.age?.takeIf { it.isNotBlank() }?.let(::add)
        add("出场台词 ${role.dialogueCount} 句")
    }.joinToString(" · ")
    val aliasText = role.aliases
        .filter { it.isNotBlank() && it != role.characterName }
        .take(5)
        .joinToString(" / ")

    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        onClick = { onIntent(MimoVoiceStudioIntent.ToggleExpandCharacter(role.characterKey)) },
        containerColor = if (role.status == VoiceDesignStatus.LOCKED) {
            LegadoTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
        } else {
            LegadoTheme.colorScheme.surfaceContainerLow
        },
        border = if (expanded) {
            BorderStroke(1.dp, LegadoTheme.colorScheme.primary.copy(alpha = 0.45f))
        } else {
            null
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AppText(
                            text = role.characterName,
                            style = LegadoTheme.typography.titleMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (role.userLocked) {
                            AppIcon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = "用户已锁定音色",
                                tint = LegadoTheme.colorScheme.primary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                    if (aliasText.isNotBlank()) {
                        AppText(
                            text = "别名：$aliasText",
                            style = LegadoTheme.typography.labelSmall,
                            color = LegadoTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    AppText(
                        text = metaLine,
                        style = LegadoTheme.typography.bodySmall,
                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    TextCard(
                        text = badge.label,
                        backgroundColor = badge.containerColor,
                        contentColor = badge.contentColor,
                    )
                    AppIcon(
                        imageVector = if (expanded) {
                            Icons.Default.KeyboardArrowUp
                        } else {
                            Icons.Default.KeyboardArrowDown
                        },
                        contentDescription = if (expanded) "收起角色操作区" else "展开角色操作区",
                        tint = LegadoTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            if (!expanded && role.voiceDesignPrompt.isNotBlank()) {
                AppText(
                    text = role.voiceDesignPrompt,
                    style = LegadoTheme.typography.bodySmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HorizontalDivider(
                        color = LegadoTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    )

                    AppTextField(
                        value = promptDraft,
                        onValueChange = { promptDraft = it },
                        label = "音色白描（1–2 句，勿写语速）",
                        placeholderText = "例：清冷克制的青年男声，中低音区共鸣沉稳，吐字利落带轻微沙哑质感。",
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    AppText(
                        text = "提示：请描述年龄、声线质地、音色冷暖与共鸣特征；勿写“语速快/慢”，避免 voiceclone 克隆出固定拖音。",
                        style = LegadoTheme.typography.labelSmall,
                        color = LegadoTheme.colorScheme.onSurfaceVariant,
                    )

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        MediumTonalButton(
                            onClick = {
                                onIntent(
                                    MimoVoiceStudioIntent.DrawCandidates(
                                        characterKey = role.characterKey,
                                        promptOverride = promptDraft.trim().takeIf { it.isNotBlank() },
                                        count = 3,
                                    )
                                )
                            },
                            enabled = hasMimoEngine && !isDesigning && !isBusy,
                            icon = Icons.Default.AutoAwesome,
                            text = if (isDesigning) "抽卡生成中…" else "抽卡 3 次",
                            contentDescription = "为 ${role.characterName} 抽卡生成 3 条候选音色",
                        )

                        SmallOutlinedButton(
                            onClick = {
                                onIntent(
                                    MimoVoiceStudioIntent.SaveVoicePrompt(
                                        characterKey = role.characterKey,
                                        prompt = promptDraft.trim(),
                                    )
                                )
                            },
                            enabled = !isBusy && promptDraft.trim() != role.voiceDesignPrompt.trim(),
                            icon = Icons.Default.Save,
                            text = "保存白描",
                            contentDescription = "保存音色白描",
                        )

                        if (role.isExtra) {
                            SmallTonalButton(
                                onClick = {
                                    onIntent(
                                        MimoVoiceStudioIntent.PromoteExtraToCustomVoice(
                                            role.characterKey
                                        )
                                    )
                                },
                                enabled = !isBusy,
                                icon = Icons.Default.ArrowUpward,
                                text = "龙套晋升为专属音色",
                                contentDescription = "将龙套 ${role.characterName} 晋升为专属音色",
                            )
                        }

                        if (role.status == VoiceDesignStatus.LOCKED ||
                            role.candidates.isNotEmpty() ||
                            !role.lockedVoiceId.isNullOrBlank()
                        ) {
                            SmallOutlinedButton(
                                onClick = {
                                    onIntent(
                                        MimoVoiceStudioIntent.ResetToPreset(role.characterKey)
                                    )
                                },
                                enabled = !isBusy && !isDesigning,
                                icon = Icons.Default.Restore,
                                text = "重置回预置音色",
                                contentDescription = "将 ${role.characterName} 重置回预置音色",
                            )
                        }
                    }

                    val lockedPath = role.lockedSamplePath?.takeIf { it.isNotBlank() }
                    if (role.status == VoiceDesignStatus.LOCKED && lockedPath != null) {
                        val lockedPlaybackId = "$LOCKED_SAMPLE_PLAYBACK_PREFIX${role.characterKey}"
                        val isPlayingLocked = playingCandidateId == lockedPlaybackId
                        NormalCard(
                            modifier = Modifier.fillMaxWidth(),
                            containerColor = LegadoTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    AppIcon(
                                        imageVector = Icons.Default.RecordVoiceOver,
                                        contentDescription = null,
                                        tint = LegadoTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    AppText(
                                        text = "当前已锁盘 voiceclone 样本",
                                        style = LegadoTheme.typography.labelMedium,
                                        color = LegadoTheme.colorScheme.onSecondaryContainer,
                                    )
                                }
                                SmallTonalButton(
                                    onClick = {
                                        onIntent(
                                            MimoVoiceStudioIntent.TogglePlayCandidate(
                                                candidateId = lockedPlaybackId,
                                                filePath = lockedPath,
                                            )
                                        )
                                    },
                                    icon = if (isPlayingLocked) Icons.Default.Stop else Icons.Default.PlayArrow,
                                    text = if (isPlayingLocked) "停止" else "试听锁定音色",
                                    contentDescription = if (isPlayingLocked) "停止试听" else "试听当前锁定音色",
                                )
                            }
                        }
                    }

                    if (isDesigning) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                            AppText(
                                text = "正在调用 voicedesign 生成 3 条 28KB MP3 试听候选…",
                                style = LegadoTheme.typography.bodySmall,
                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (role.candidates.isNotEmpty()) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            AppText(
                                text = "抽卡候选样本（${role.candidates.size} 条）",
                                style = LegadoTheme.typography.labelMedium,
                                color = LegadoTheme.colorScheme.onSurfaceVariant,
                            )
                            role.candidates.forEachIndexed { index, candidate ->
                                CandidateRow(
                                    index = index + 1,
                                    candidate = candidate,
                                    isPlaying = playingCandidateId == candidate.id,
                                    isBusy = isBusy,
                                    onTogglePlay = {
                                        onIntent(
                                            MimoVoiceStudioIntent.TogglePlayCandidate(
                                                candidateId = candidate.id,
                                                filePath = candidate.filePath,
                                            )
                                        )
                                    },
                                    onLock = {
                                        onIntent(
                                            MimoVoiceStudioIntent.LockCandidate(
                                                characterKey = role.characterKey,
                                                candidateId = candidate.id,
                                            )
                                        )
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CandidateRow(
    index: Int,
    candidate: MimoCandidateUi,
    isPlaying: Boolean,
    isBusy: Boolean,
    onTogglePlay: () -> Unit,
    onLock: () -> Unit,
) {
    val metricsText = formatCandidateMetrics(candidate.durationMs, candidate.fileBytes)
    NormalCard(
        modifier = Modifier.fillMaxWidth(),
        containerColor = if (candidate.isLockedSample) {
            LegadoTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            LegadoTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.65f)
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppText(
                        text = "候选 #$index",
                        style = LegadoTheme.typography.titleSmall,
                    )
                    if (candidate.isLockedSample) {
                        TextCard(
                            text = "已锁盘",
                            backgroundColor = LegadoTheme.colorScheme.primary,
                            contentColor = LegadoTheme.colorScheme.onPrimary,
                        )
                    }
                }
                AppText(
                    text = metricsText,
                    style = LegadoTheme.typography.labelSmall,
                    color = LegadoTheme.colorScheme.onSurfaceVariant,
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SmallTonalButton(
                    onClick = onTogglePlay,
                    selected = isPlaying,
                    icon = if (isPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                    text = if (isPlaying) "停止" else "试听",
                    contentDescription = if (isPlaying) "停止试听候选 $index" else "试听候选 $index",
                )
                Spacer(modifier = Modifier.width(2.dp))
                SmallTonalButton(
                    onClick = onLock,
                    enabled = !isBusy,
                    selected = candidate.isLockedSample,
                    icon = Icons.Default.Check,
                    text = if (candidate.isLockedSample) "已锁定" else "锁定为角色音色",
                    contentDescription = "锁定候选 $index 为角色音色",
                )
            }
        }
    }
}

private data class StatusBadgeStyle(
    val label: String,
    val containerColor: Color,
    val contentColor: Color,
)

@Composable
private fun directorStatusBadge(
    status: MimoDirectorStatus,
    currentChapterAnnotations: Int,
): StatusBadgeStyle = when (status) {
    MimoDirectorStatus.Idle -> if (currentChapterAnnotations > 0) {
        StatusBadgeStyle(
            label = "已就绪",
            containerColor = LegadoTheme.colorScheme.primaryContainer,
            contentColor = LegadoTheme.colorScheme.onPrimaryContainer,
        )
    } else {
        StatusBadgeStyle(
            label = "空闲",
            containerColor = LegadoTheme.colorScheme.surfaceContainerHigh,
            contentColor = LegadoTheme.colorScheme.onSurfaceVariant,
        )
    }
    is MimoDirectorStatus.AnalyzingChapter -> StatusBadgeStyle(
        label = "分析中",
        containerColor = LegadoTheme.colorScheme.tertiaryContainer,
        contentColor = LegadoTheme.colorScheme.onTertiaryContainer,
    )
    is MimoDirectorStatus.CastingRole -> StatusBadgeStyle(
        label = "定妆中",
        containerColor = LegadoTheme.colorScheme.tertiaryContainer,
        contentColor = LegadoTheme.colorScheme.onTertiaryContainer,
    )
    is MimoDirectorStatus.Ready -> StatusBadgeStyle(
        label = "已就绪",
        containerColor = LegadoTheme.colorScheme.primaryContainer,
        contentColor = LegadoTheme.colorScheme.onPrimaryContainer,
    )
    is MimoDirectorStatus.Error -> StatusBadgeStyle(
        label = "失败",
        containerColor = LegadoTheme.colorScheme.errorContainer,
        contentColor = LegadoTheme.colorScheme.onErrorContainer,
    )
}

@Composable
private fun roleStatusBadge(
    role: MimoRoleCardUi,
    isDesigning: Boolean,
): StatusBadgeStyle = when {
    isDesigning || role.status == VoiceDesignStatus.DESIGNING -> StatusBadgeStyle(
        label = "抽卡中…",
        containerColor = LegadoTheme.colorScheme.tertiaryContainer,
        contentColor = LegadoTheme.colorScheme.onTertiaryContainer,
    )
    role.status == VoiceDesignStatus.LOCKED -> StatusBadgeStyle(
        label = "已锁盘 voiceclone",
        containerColor = LegadoTheme.colorScheme.primaryContainer,
        contentColor = LegadoTheme.colorScheme.onPrimaryContainer,
    )
    role.status == VoiceDesignStatus.CANDIDATES_READY -> StatusBadgeStyle(
        label = "抽卡待选",
        containerColor = LegadoTheme.colorScheme.secondaryContainer,
        contentColor = LegadoTheme.colorScheme.onSecondaryContainer,
    )
    role.isExtra -> StatusBadgeStyle(
        label = "龙套池",
        containerColor = LegadoTheme.colorScheme.surfaceContainerHigh,
        contentColor = LegadoTheme.colorScheme.onSurfaceVariant,
    )
    else -> StatusBadgeStyle(
        label = "预置音色",
        containerColor = LegadoTheme.colorScheme.surfaceContainerHigh,
        contentColor = LegadoTheme.colorScheme.onSurfaceVariant,
    )
}

internal fun formatCandidateMetrics(durationMs: Long, fileBytes: Long): String {
    val durationText = if (durationMs > 0L) {
        String.format(Locale.US, "%.1fs", durationMs / 1000.0)
    } else {
        "未知时长"
    }
    val kb = (fileBytes / 1024.0).coerceAtLeast(0.0)
    val sizeText = if (fileBytes > 0L) {
        String.format(Locale.US, "%.1f KB", kb)
    } else {
        "0 KB"
    }
    return "$durationText · $sizeText · MP3"
}
