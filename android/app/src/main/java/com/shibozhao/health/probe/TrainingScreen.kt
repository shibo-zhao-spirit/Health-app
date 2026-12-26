package com.shibozhao.health.probe

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

@Composable
fun TrainingPage(model: TrainingModel, busy: Boolean, message: String) {
    val editor = model.editor
    val history = model.history
    val today = trainingToday()
    LaunchedEffect(today, history.requestedFor, busy, history.visible, editor) {
        if (!busy && (editor == null || history.visible) && history.requestedFor != today) history.refresh()
    }
    if (history.visible) {
        HistoryPage(model, busy, message)
    } else if (editor == null) {
        TrainingHome(model, busy)
    } else {
        LaunchedEffect(editor) {
            if (!busy && editor.draft.type != TrainingType.REST && !model.referenceReady) model.loadExercises()
        }
        TrainingForm(
            editor, model.catalog, busy, message, model.failure, model::reference,
            onReload = if (!model.referenceReady && editor.draft.type != TrainingType.REST) model::loadExercises else null,
            onCancel = model::abandon, onSave = model::save, onHistory = history::open,
        )
    }
}

@Composable
private fun TrainingHome(model: TrainingModel, busy: Boolean) {
    val colors = MaterialTheme.colorScheme
    val history = model.history
    LazyColumn(
        Modifier.fillMaxSize(), contentPadding = PaddingValues(18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(trainingToday().toString() + "  ·  上海时间", color = colors.onSurfaceVariant)
                    Text("训练记录", style = MaterialTheme.typography.headlineMedium)
                }
                OutlinedButton(onClick = history::open, enabled = !busy) { Text("训练历史") }
            }
        }
        if (model.notice.isNotBlank()) item {
            Surface(shape = MaterialTheme.shapes.medium, color = colors.primaryContainer) {
                Text(model.notice, Modifier.fillMaxWidth().padding(16.dp))
            }
        }
        item {
            when {
                busy -> LinearProgressIndicator(Modifier.fillMaxWidth())
                history.failure.isNotBlank() -> TextButton(onClick = history::refresh) {
                    Text("未能读取上次记录，点此重试")
                }
                history.rows != null -> CycleHint(history.latest)
            }
        }
        item { Text("今天练什么？", style = MaterialTheme.typography.titleMedium) }
        for (pair in TrainingType.entries.chunked(2)) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    for (type in pair) {
                        Surface(
                            onClick = { model.start(type) }, enabled = !busy,
                            modifier = Modifier.weight(1f), shape = MaterialTheme.shapes.large,
                            color = colors.surface,
                        ) {
                            Column(Modifier.heightIn(min = 118.dp).padding(16.dp),
                                verticalArrangement = Arrangement.SpaceBetween) {
                                Text(type.label, style = MaterialTheme.typography.headlineSmall, color = colors.primary)
                                Text(when (type) {
                                    TrainingType.PUSH -> "胸、肩、肱三头肌"
                                    TrainingType.PULL -> "背、肱二头肌"
                                    TrainingType.LEGS_ABS -> "腿部和腹部合练"
                                    TrainingType.REST -> "点击直接保存"
                                }, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TrainingForm(
    editor: TrainingEditor, catalog: List<Exercise>, busy: Boolean, progress: String, failure: String,
    reference: (Long) -> String?, onReload: (() -> Unit)?, onCancel: () -> Unit, onSave: () -> Unit,
    onHistory: (() -> Unit)? = null, correcting: Boolean = false,
) {
    val draft = editor.draft
    val rest = draft.type == TrainingType.REST
    val colors = MaterialTheme.colorScheme
    val names = remember(catalog) { catalog.associate { it.id to it.name } }
    var pick by remember(editor) { mutableStateOf(false) }
    var discard by remember(editor) { mutableStateOf(false) }
    fun cancel() {
        if (correcting || draft.sets.isNotEmpty()) discard = true else onCancel()
    }
    BackHandler(enabled = correcting && !discard && !pick) { if (!busy) cancel() }
    val focus = LocalFocusManager.current
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    fun reveal(index: Int) {
        focus.clearFocus()
        scope.launch { list.scrollToItem(index) }
    }
    if (pick) {
        ExercisePicker(draft.type, catalog, reference, onPick = {
            editor.append(it.id)
            pick = false
            reveal(editor.draft.sets.lastIndex)
        }, onDismiss = { pick = false })
    }
    if (discard) {
        AlertDialog(
            onDismissRequest = { discard = false }, title = { Text("放弃本次填写？") },
            text = { Text("未保存的内容会被清除。") },
            confirmButton = { TextButton(onClick = { discard = false; onCancel() }) { Text("放弃填写") } },
            dismissButton = { TextButton(onClick = { discard = false }) { Text("继续记录") } },
        )
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
                Text("${draft.type.label}  ·  ${draft.date}", style = MaterialTheme.typography.titleLarge)
                if (!rest) {
                    val warmups = draft.sets.count { it.warmup }
                    Text("正式 ${draft.sets.size - warmups} 组   热身 $warmups 组", color = colors.onSurfaceVariant)
                }
            }
            if (onHistory != null) TextButton(enabled = !busy, onClick = onHistory) { Text("历史") }
            TextButton(enabled = !busy, onClick = ::cancel) { Text(if (correcting) "取消修正" else "重选类型") }
        }
        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(progress, color = colors.primary)
        }
        LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(vertical = 8.dp)) {
            if (draft.sets.isEmpty() && !busy) item {
                Text(if (rest) "休息日无需添加训练组。" else "先添加动作，再填写每组的重量、次数和 RIR。\nRIR 是这一组结束时还能做的次数，范围为 0–5。",
                    color = colors.onSurfaceVariant, modifier = Modifier.padding(vertical = 16.dp))
            }
            itemsIndexed(draft.sets) { index, row ->
                TrainingSetCard(index, row, names[row.exerciseId] ?: "动作 #${row.exerciseId}",
                    reference(row.exerciseId), !busy,
                    onChange = { editor.update(index, it) },
                    onDelete = { focus.clearFocus(); editor.remove(index) },
                    onAdd = { editor.insertAfter(index, false); reveal(index + 1) },
                    onCopy = { editor.insertAfter(index, true); reveal(index + 1) })
            }
        }
        if (!busy && onReload != null) {
            TextButton(onClick = onReload) { Text(if (correcting) "重新加载动作" else "重新加载动作和上次训练") }
        }
        val error = editor.error.ifBlank { failure }
        if (error.isNotBlank() && !busy) Text(error, color = colors.error)
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!rest) OutlinedButton(onClick = { focus.clearFocus(); pick = true },
                enabled = !busy && catalog.isNotEmpty(), modifier = Modifier.weight(1f).heightIn(min = 56.dp)) {
                Text("＋ 添加动作")
            }
            Button(onClick = { focus.clearFocus(); onSave() }, enabled = !busy,
                modifier = Modifier.weight(1f).heightIn(min = 56.dp)) {
                Text(when {
                    correcting -> "保存修正"
                    rest -> "重试保存休息日"
                    else -> "保存训练"
                })
            }
        }
    }
}
