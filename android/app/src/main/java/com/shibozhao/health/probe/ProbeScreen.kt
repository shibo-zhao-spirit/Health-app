package com.shibozhao.health.probe

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord

@Composable
fun ProbeScreen(
    purpose: String,
    granted: Set<String>?,
    busy: Boolean,
    status: String,
    report: Report?,
    authorize: () -> Unit,
    settings: () -> Unit,
    read: () -> Unit,
) {
    val scroll = rememberLazyListState()
    val inputs = remember(report) { mutableStateMapOf<Int, String>() }
    var selected by remember(report) { mutableStateOf<Kind?>(null) }
    val detail = selected
    val screen = Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp)
    if (detail != null && report != null) {
        BackHandler { selected = null }
        Records(screen, detail, report.sections.getValue(detail).rows) { selected = null }
        return
    }

    LazyColumn(screen, state = scroll, verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(vertical = 16.dp)) {
        item {
            Heading("Health Connect · 7 天探查")
            Text(purpose, style = MaterialTheme.typography.bodySmall)
        }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = authorize, enabled = !busy && granted != null && granted != permissions) {
                    Text("申请缺少的权限")
                }
                TextButton(onClick = settings, enabled = !busy) { Text("权限设置") }
            }
            Button(onClick = read, modifier = Modifier.fillMaxWidth(), enabled = !busy) {
                Text(when {
                    granted == null -> "重新检查"
                    report == null -> "读取 7 天并探查权限"
                    else -> "重读并比较 ID"
                })
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (status.isNotEmpty()) Text(status, color = MaterialTheme.colorScheme.primary)
            if (granted != null) {
                Text("已授权 ${granted.size} / ${permissions.size}")
                Text(Kind.entries.joinToString("  ") {
                    "${it.label} ${if (it.permission in granted) "✓" else "未授权"}"
                })
            }
        }
        if (report == null) return@LazyColumn
        item {
            Heading("记录与来源")
            val range = report.range
            Text("上海时间 · 含起点，不含终点\n${range.start.atZone(zone).toLocalDateTime()} → " +
                "${range.end.atZone(zone).toLocalDateTime()}")
            Text("按同类、同包名和同开始时间与上次对照。点原始记录查看字段。", style = MaterialTheme.typography.bodySmall)
        }
        items(Kind.entries) { kind ->
            val section = report.sections.getValue(kind)
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text(kind.label, style = MaterialTheme.typography.titleMedium)
                    Text(section.status)
                    if (section.rows.isNotEmpty()) {
                        TextButton(onClick = { selected = kind }) { Text("查看原始记录 →") }
                    }
                }
            }
        }
        item {
            Heading("原始心率间隔")
            Text("按来源排序，间隔仅计不同时间戳。")
            Text(report.heart)
            Heading("睡眠时段内的心率")
            Text("按睡眠会话与读取窗口的交集统计，包含会话内清醒期。")
            if (report.nights.isEmpty()) {
                Text(if (report.sections.getValue(Kind.SLEEP).index == null) "睡眠不可读" else "没有睡眠记录")
            }
        }
        items(report.nights) { night ->
            HorizontalDivider()
            Text(night)
        }
        item {
            Heading("每日聚合步数")
            Text("Health Connect 全来源 COUNT_TOTAL。填入 Gadgetbridge 同日显示值，今天仅统计至读取时刻。")
            if (report.steps.isEmpty()) Text("步数未授权，未聚合。")
        }
        items(report.steps.size) { i ->
            val day = report.steps[i]
            val value = inputs[i].orEmpty()
            Column {
                HorizontalDivider()
                Text("${day.day.start.atZone(zone).toLocalDate()} ${if (i == 0) "（今天）" else ""} · " +
                    (day.total?.let { "$it 步" } ?: day.error ?: "无聚合值"))
                if (day.total != null) {
                    OutlinedTextField(
                        value = value,
                        onValueChange = { inputs[i] = it },
                        label = { Text("Gadgetbridge 步数") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(compareSteps(day.total, value))
                }
            }
        }
    }
}

@Composable
private fun Heading(title: String) {
    Text(title, Modifier.padding(vertical = 6.dp), style = MaterialTheme.typography.titleLarge)
}

@Composable
private fun Records(modifier: Modifier, kind: Kind, rows: List<Row>, back: () -> Unit) {
    var expanded by remember { mutableIntStateOf(-1) }
    Column(modifier) {
        TextButton(onClick = back) { Text("← 返回探查") }
        Heading("${kind.label} · ${rows.size} 条")
        Text("原始时间为 UTC（Z）。点心率或睡眠记录展开明细。", style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.weight(1f)) {
            @Composable fun record(i: Int) {
                val row = rows[i]
                val metadata = row.record.metadata
                HorizontalDivider(Modifier.padding(vertical = 10.dp))
                Text("#${i + 1}   ${row.value}", style = MaterialTheme.typography.titleMedium)
                Text("${row.start} → ${row.end}\ndataOrigin.packageName = ${row.origin}\n" +
                    "metadata.id = ${row.id}\nlastModifiedTime = ${metadata.lastModifiedTime}")
                if (row.record is HeartRateRecord || row.record is SleepSessionRecord) {
                    TextButton(onClick = { expanded = if (expanded == i) -1 else i }) {
                        Text(if (expanded == i) "收起明细" else "展开明细")
                    }
                }
            }
            val open = expanded
            if (open < 0) {
                items(rows.size) { record(it) }
            } else {
                items(open + 1) { record(it) }
                when (val source = rows[open].record) {
                    is HeartRateRecord -> items(source.samples) { sample ->
                        Text("${sample.time}   ${sample.beatsPerMinute} bpm")
                    }
                    is SleepSessionRecord -> items(source.stages) { stage ->
                        Text("${stage.startTime} → ${stage.endTime}\nstage = ${stageName(stage.stage)}")
                    }
                }
                items(rows.size - open - 1) { record(open + 1 + it) }
            }
        }
    }
}
