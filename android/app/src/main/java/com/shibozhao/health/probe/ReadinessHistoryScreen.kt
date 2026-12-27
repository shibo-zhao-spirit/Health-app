package com.shibozhao.health.probe

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun ReadinessHistoryPage(model: ReadinessHistoryModel, busy: Boolean, progress: String) {
    val day = model.selected
    val list = rememberLazyListState()
    val colors = MaterialTheme.colorScheme
    // 从今日页打卡或生成新版本后切回，也重新读取同日的全部版本。
    LaunchedEffect(model) { model.refresh() }
    BackHandler { model.back() }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = model::back, enabled = !busy) { Text(if (day == null) "返回历史" else "返回趋势") }
            Text(if (day == null) "准备度趋势" else day.date.toString(), Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = model::refresh, enabled = !busy) { Text("刷新") }
        }
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(progress, Modifier.padding(horizontal = 16.dp))
        }
        if (model.failure.isNotEmpty()) {
            Text(model.failure, Modifier.padding(horizontal = 16.dp), color = colors.error)
        }
        if (day != null) {
            ReadinessDetails(day, !busy, model::recalculate)
        } else {
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item {
                    Text("最近 14 天  ·  上海时间", style = MaterialTheme.typography.titleMedium)
                    Text("每天显示最新结果，点开日期查看明细和旧版本。", style = MaterialTheme.typography.bodyMedium)
                }
                items(model.days.orEmpty(), key = { it.date.toEpochDay() }) { row ->
                    val latest = row.latest
                    Card(onClick = { model.select(row) }, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = colors.surface)) {
                        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(row.date.toString(), style = MaterialTheme.typography.titleMedium)
                                Text(latest?.tier?.label ?: "暂无快照", color = colors.onSurfaceVariant)
                            }
                            Text(latest?.scoreText ?: "—", color = colors.primary, style = MaterialTheme.typography.titleMedium)
                            Text("  ›", style = MaterialTheme.typography.titleLarge)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadinessDetails(day: ReadinessDay, enabled: Boolean, recalculate: () -> Unit) {
    val latest = day.latest
    var viewing by remember(day.date, latest?.id) { mutableStateOf(latest) }
    val list = rememberLazyListState()
    val current = viewing
    LaunchedEffect(current?.id) { list.scrollToItem(0) }
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            if (current == null) {
                Text("当天暂无快照，可根据已同步的数据生成。")
            } else {
                Text(if (current == latest) "最新版本  ·  #${current.id}" else "历史版本  ·  #${current.id}",
                    style = MaterialTheme.typography.titleMedium)
            }
            OutlinedButton(onClick = recalculate, enabled = enabled,
                modifier = Modifier.padding(top = 8.dp).fillMaxWidth().heightIn(min = 52.dp)) {
                Text(if (latest == null) "生成当天准备度" else "按补同步数据重算 · 保留旧版")
            }
        }
        if (current != null) item { SnapshotCard(current) }
        if (day.versions.size > 1) {
            item { Text("当天全部版本  ·  上海时间", style = MaterialTheme.typography.titleMedium) }
            items(day.versions, key = { it.id }) { version ->
                Card(onClick = { viewing = version }, enabled = enabled, modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = if (version == current)
                        MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)) {
                    Column(Modifier.padding(14.dp)) {
                        Text("#${version.id}   ${version.generatedAt.shanghaiTime()} 生成")
                        Text("${version.tier.label}  ·  ${version.scoreText}", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}
