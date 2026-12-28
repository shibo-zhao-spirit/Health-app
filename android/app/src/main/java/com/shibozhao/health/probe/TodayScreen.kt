package com.shibozhao.health.probe

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first

@Composable
fun TodayPage(model: TodayModel, host: SyncModel, granted: Set<String>?,
    supported: Boolean, notice: String, focusCheckin: Boolean, focused: () -> Unit,
    requestBackground: () -> Unit,
) {
    val sync by syncStatus.collectAsState()
    val busy = host.busy
    val data = model.data
    val draft = model.draft
    val list = rememberLazyListState()
    val colors = MaterialTheme.colorScheme
    LaunchedEffect(model) {
        // 登录恢复和令牌轮换共用同一任务通道。跨上海午夜后清空上一日的填写状态。
        while (true) {
            snapshotFlow { host.busy }.first { !it }
            model.refresh()
            val tomorrow = trainingToday().plusDays(1).atStartOfDay(zone).toInstant()
            delay(Duration.between(Instant.now(), tomorrow).toMillis().coerceAtLeast(1000))
        }
    }
    LaunchedEffect(data?.snapshot?.id, data?.date, focusCheckin, busy) {
        if (focusCheckin && !busy && data != null && data.date == trainingToday()) {
            // 标题、同步状态、可选快照、概览之后就是打卡区。
            list.scrollToItem(if (data.snapshot == null) 3 else 4)
            focused()
        }
    }
    LaunchedEffect(data?.snapshot?.id) {
        if (!focusCheckin && data?.snapshot != null) list.scrollToItem(0)
    }
    LazyColumn(
        Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("今日", style = MaterialTheme.typography.headlineMedium)
                    Text("${data?.date ?: trainingToday()}  ·  上海时间", color = colors.onSurfaceVariant)
                }
                OutlinedButton(onClick = model::refresh, enabled = !busy) { Text("刷新") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            if (model.failure.isNotBlank()) {
                Text(model.failure, color = colors.error)
                if (data != null) Text("下方为上次读取的结果，请刷新核对。")
            }
        }
        item {
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = colors.surface)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val last = if (sync.time == 0L) "尚未同步" else
                        "上次同步 ${Instant.ofEpochMilli(sync.time).shanghaiTime()} · ${sync.outcome}"
                    Text(last, style = MaterialTheme.typography.titleSmall,
                        color = if ("失败" in last) colors.error else colors.primary)
                    Text("待重试 ${sync.pending.size} 批" +
                        if (sync.dropped == 0) "" else " · 已丢弃最早的 ${sync.dropped} 批")
                    when {
                        notice.isNotBlank() -> Text(notice)
                        granted == null -> Text("正在核对健康权限…")
                        syncTypes.keys.none { it in granted } -> Text("请先到「手动同步」授权健康数据读取")
                        !supported -> Text("设备不支持后台读取，仅前台同步")
                        BACKGROUND_READ !in granted -> {
                            Text("未授权后台读取，仅前台同步。允许后每 6 小时读取并上传最近 7 天。")
                            TextButton(onClick = requestBackground, enabled = !busy) { Text("允许后台读取") }
                        }
                        else -> Text("每 6 小时自动同步 · 联网后重试", color = colors.onSurfaceVariant)
                    }
                }
            }
        }
        if (data == null) return@LazyColumn
        if (data.snapshot != null) item {
            SnapshotCard(data.snapshot) {
                if (data.aiEnabled && data.date == trainingToday()) {
                    ExplanationPanel(model.owner, data.snapshot.id, host)
                }
            }
        }
        item {
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = colors.surface)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("今日概览", style = MaterialTheme.typography.titleLarge)
                    for ((metric, kind) in listOf(data.sleep to Kind.SLEEP, data.heart to Kind.HEART, data.steps to Kind.STEPS)) {
                        Column {
                            Text(metric.name, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                            Text(metric.display(granted?.contains(kind.permission)), style = MaterialTheme.typography.titleMedium)
                            val cutoff = metric.until?.let { "数据截至 ${it.shanghaiTime()}" }
                                ?: "暂无同步截止时间 · 查询于 ${data.asOf.shanghaiTime()}"
                            Text(cutoff, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    HorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("最近训练  ·  ${data.recent}")
                        Text("下一次建议  ·  ${data.next}", style = MaterialTheme.typography.titleMedium, color = colors.primary)
                        Text("训练与建议截至 ${data.asOf.shanghaiTime()}", color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        if (draft != null) {
            item {
                CheckinForm(draft, !busy, { model.draft = it })
                if (model.failure.isNotBlank()) Text(model.failure, color = colors.error)
                Button(onClick = model::submit, enabled = draft.complete && !busy,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 56.dp)) {
                    Text(when {
                        busy -> host.message
                        !draft.complete -> "请完成以上四项"
                        else -> "提交打卡并查看准备度"
                    })
                }
                if (data.checkin != null) {
                    TextButton(onClick = { model.draft = null }, enabled = !busy) { Text("取消修改") }
                }
            }
        } else item {
            OutlinedButton(onClick = { model.draft = data.checkin }, enabled = !busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("修改今日打卡") }
        }
        if (data.checkin == null || draft == null) item {
            TextButton(onClick = model::generate, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(if (data.checkin == null) "暂不打卡，按已有数据生成准备度" else "按最新同步数据重新生成")
            }
        }
    }
}

@Composable
private fun ExplanationPanel(owner: Account, id: Long, host: SyncModel) {
    val scope = rememberCoroutineScope()
    var loading by remember(owner, id) { mutableStateOf(false) }
    var result by remember(owner, id) { mutableStateOf<String?>(null) }
    var disabled by remember(owner, id) { mutableStateOf(false) }
    if (disabled) return
    when {
        loading -> Text("正在生成中文说明… 下方可直接查看规则原文。")
        result == "" -> Text("AI 解释暂不可用，以下为规则原文。")
        result != null -> {
            Text("AI 解释", style = MaterialTheme.typography.titleSmall)
            Text(result.orEmpty())
        }
        else -> {
            Text("生成说明会将本次档位、分数、规则解释与缺失项发送给服务器配置的模型，不含打卡备注。",
                style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                loading = true
                scope.launch {
                    try {
                        val text = host.explain(owner, id)
                        disabled = text == null
                        result = text
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        result = ""
                    } finally {
                        loading = false
                    }
                }
            }) { Text("生成 AI 解释") }
        }
    }
}

@Composable
fun SnapshotCard(snapshot: ReadinessSnapshot, explanation: (@Composable () -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography
    val background = when (snapshot.tier) {
        Tier.NORMAL -> colors.primaryContainer
        Tier.REDUCE -> colors.tertiaryContainer
        Tier.REST -> colors.errorContainer
        Tier.UNKNOWN -> colors.surfaceVariant
    }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = colors.surface)) {
        Column(Modifier.fillMaxWidth()) {
            Surface(Modifier.fillMaxWidth(), color = background) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("训练准备度参考  ·  ${snapshot.date}", style = style.labelLarge)
                    Text(snapshot.tier.label, style = style.headlineMedium)
                    Text("${snapshot.scoreText}   ·   置信度${snapshot.confidence}", style = style.titleMedium)
                    if (snapshot.tier == Tier.UNKNOWN) Text("打卡和昨夜睡眠都缺失，请先打卡或同步。")
                    if (snapshot.rules.isNotEmpty()) Text("触发原因  ·  ${snapshot.rules.joinToString("、")}")
                    snapshot.suggestion?.let { Text(it, style = style.titleMedium) }
                }
            }
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                explanation?.invoke()
                snapshot.dimensions.forEach { d ->
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(d.name, Modifier.weight(1f), style = style.titleSmall)
                            Text(if (d.score == null) "未计分" else
                                String.format(Locale.CHINA, "%d 分 · 权重 %.1f%%", d.score, d.weight * 100),
                                color = colors.primary, style = style.labelLarge)
                        }
                        Text(d.explanation, color = colors.onSurfaceVariant, style = style.bodyMedium)
                    }
                }
                HorizontalDivider()
                Text("缺失或未计入  ·  ${snapshot.missing.joinToString("、").ifEmpty { "无" }}", style = style.bodyMedium)
                Text("输入截至 ${snapshot.inputUntil.shanghaiTime()}\n生成于 ${snapshot.generatedAt.shanghaiTime()} · 规则 ${snapshot.version}",
                    style = style.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun CheckinForm(draft: CheckinDraft, enabled: Boolean, change: (CheckinDraft) -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("晨间打卡", style = MaterialTheme.typography.titleLarge)
            Rating("疲劳  ·  1 轻松，5 很累", draft.fatigue, enabled) { change(draft.copy(fatigue = it)) }
            Text("酸痛部位  ·  可多选", style = MaterialTheme.typography.titleMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                sorePartLabels.forEach { (part, label) ->
                    Choice(label, part in draft.soreParts, enabled) { change(draft.toggle(part)) }
                }
            }
            Rating("酸痛程度  ·  1 无或很轻，5 很重", draft.soreness, enabled) { change(draft.copy(soreness = it)) }
            Rating("睡眠质量  ·  1 很差，5 很好", draft.sleepQuality, enabled) { change(draft.copy(sleepQuality = it)) }
            OutlinedTextField(value = draft.notes, onValueChange = { if (it.length <= 1000) change(draft.copy(notes = it)) },
                modifier = Modifier.fillMaxWidth(), label = { Text("备注（选填）") }, enabled = enabled, maxLines = 4)
        }
    }
}

@Composable
private fun Rating(title: String, value: Int?, enabled: Boolean, change: (Int) -> Unit) {
    Text(title, style = MaterialTheme.typography.titleMedium)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        for (i in 1..5) Choice(i.toString(), value == i, enabled) { change(i) }
    }
}

@Composable
private fun RowScope.Choice(label: String, selected: Boolean, enabled: Boolean, click: () -> Unit) {
    Button(onClick = click, modifier = Modifier.weight(1f).heightIn(min = 54.dp), enabled = enabled,
        shape = MaterialTheme.shapes.medium, contentPadding = PaddingValues(0.dp),
        colors = if (selected) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors()) {
        Text(label, style = MaterialTheme.typography.titleMedium)
    }
}
