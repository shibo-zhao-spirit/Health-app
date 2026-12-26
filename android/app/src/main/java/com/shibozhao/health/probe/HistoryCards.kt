package com.shibozhao.health.probe

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

private val historyClock = DateTimeFormatter.ofPattern("HH:mm", Locale.CHINA)

private fun TrainingDraft.timeRange(): String? {
    val start = OffsetDateTime.parse(startAt ?: return null).atZoneSameInstant(zone)
    val end = OffsetDateTime.parse(endAt ?: return null).atZoneSameInstant(zone)
    val endDay = when (end.toLocalDate()) {
        date -> ""
        date.plusDays(1) -> "次日 "
        else -> "${end.toLocalDate()} "
    }
    return "${start.format(historyClock)} – $endDay${end.format(historyClock)}  ·  上海时间"
}

@Composable
fun HistoryCard(summary: TrainingSummary, enabled: Boolean, onClick: () -> Unit) {
    val draft = summary.session.draft
    val colors = MaterialTheme.colorScheme
    Card(onClick = onClick, enabled = enabled, modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = colors.surface)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(draft.type.label, style = MaterialTheme.typography.titleLarge, color = colors.primary)
                Text(draft.date.toString(), Modifier.weight(1f).padding(start = 12.dp),
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                Text("查看详情 ›", color = colors.primary, style = MaterialTheme.typography.labelLarge)
            }
            VolumeLine(summary)
        }
    }
}

@Composable
private fun VolumeLine(summary: TrainingSummary) {
    Text("正式 ${summary.workingSets} 组    ·    总容量 ${formatVolume(summary.volumeKg)} kg",
        style = MaterialTheme.typography.titleMedium)
}

@Composable
fun HistoryDetails(summary: TrainingSummary, catalog: List<Exercise>, modifier: Modifier = Modifier) {
    val draft = summary.session.draft
    val colors = MaterialTheme.colorScheme
    val names = remember(catalog) { catalog.associate { it.id to it.name } }
    LazyColumn(
        modifier = modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Surface(shape = MaterialTheme.shapes.large, color = colors.primaryContainer) {
                Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${draft.type.label}  ·  ${draft.date}", style = MaterialTheme.typography.titleLarge)
                    draft.timeRange()?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                    VolumeLine(summary)
                    draft.notes?.takeIf { it.isNotBlank() }?.let { Text("备注  $it") }
                }
            }
        }
        if (draft.sets.isEmpty()) item {
            Text("这天是休息日，没有训练组。", Modifier.padding(8.dp), color = colors.onSurfaceVariant)
        }
        itemsIndexed(draft.sets) { index, set ->
            Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = colors.surface)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("第 ${index + 1} 组", color = colors.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)
                        Text(names[set.exerciseId] ?: "动作 #${set.exerciseId}",
                            Modifier.weight(1f).padding(horizontal = 10.dp), style = MaterialTheme.typography.titleMedium)
                        Text(if (set.warmup) "热身" else "正式", style = MaterialTheme.typography.labelLarge,
                            color = if (set.warmup) colors.onSurfaceVariant else colors.primary)
                    }
                    Text("${set.weightKg} kg × ${set.reps} 次    ·    RIR ${set.rir}",
                        style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
    }
}
