package com.shibozhao.health.probe

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun CycleHint(latest: RecordedSession?) {
    val last = latest?.draft
    Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("下一次建议：${suggestedType(last?.type).label}", style = MaterialTheme.typography.titleLarge)
            Text(
                if (last == null) "还没有训练记录，可以从推开始。"
                else "上次  ${last.date}  ·  ${last.type.label}     可自由调整",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
fun HistoryPage(training: TrainingModel, busy: Boolean, progress: String) {
    val history = training.history
    if (history.readiness.visible) {
        ReadinessHistoryPage(history.readiness, busy, progress)
        return
    }
    val editing = history.editor
    val selected = history.selected
    BackHandler(enabled = editing == null) { history.back() }
    if (editing != null) {
        TrainingForm(
            editing, training.catalog, busy, progress, history.failure, reference = { null },
            onReload = if (training.catalog.isEmpty()) history::loadNames else null,
            onCancel = history::back, onSave = history::save, correcting = true,
        )
        return
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = history::back, enabled = !busy) { Text(if (selected == null) "返回记录" else "返回列表") }
            Text(if (selected == null) "最近 30 天" else "训练详情", Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge)
            if (selected == null) TextButton(onClick = history::refresh, enabled = !busy) { Text("刷新") }
        }
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(progress, Modifier.padding(horizontal = 16.dp))
        }
        if (history.notice.isNotBlank()) Text(history.notice, Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.primary)
        if (history.failure.isNotBlank()) Text(history.failure, Modifier.padding(horizontal = 16.dp),
            color = MaterialTheme.colorScheme.error)
        if (selected == null) {
            val rows = history.rows
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    FilledTonalButton(onClick = history.readiness::open, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                        Text("准备度趋势  ·  最近 14 天  ›")
                    }
                }
                if (rows != null && history.failure.isBlank()) item { CycleHint(history.latest) }
                if (rows != null && rows.isEmpty()) item {
                    Text("最近 30 天还没有训练记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                items(rows.orEmpty(), key = { it.session.id }) { summary ->
                    HistoryCard(summary, !busy) { history.select(summary) }
                }
            }
        } else {
            val editable = selected.session.draft.type != TrainingType.REST
            if (editable && training.catalog.isEmpty() && !busy) {
                TextButton(onClick = history::loadNames) { Text("重新加载动作名称") }
            }
            HistoryDetails(selected, training.catalog, Modifier.weight(1f))
            SessionActions(history, selected, editable, busy)
        }
    }
}

@Composable
private fun SessionActions(history: HistoryModel, summary: TrainingSummary, editable: Boolean, busy: Boolean) {
    val session = summary.session
    var confirm by remember(session.id) { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = { confirm = true }, enabled = !busy,
            modifier = Modifier.weight(1f).heightIn(min = 54.dp)) {
            Text("删除记录", color = MaterialTheme.colorScheme.error)
        }
        if (editable) Button(onClick = history::edit, enabled = !busy,
            modifier = Modifier.weight(1f).heightIn(min = 54.dp)) { Text("修正训练") }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("确认删除这次记录？") },
        text = { Text("${session.draft.date} · ${session.draft.type.label}，共 ${session.draft.sets.size} 组。删除后无法恢复。") },
        confirmButton = {
            TextButton(onClick = {
                confirm = false
                history.delete()
            }, enabled = !busy) { Text("确认删除", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
    )
}
