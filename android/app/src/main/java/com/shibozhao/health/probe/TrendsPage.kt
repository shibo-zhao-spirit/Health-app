package com.shibozhao.health.probe

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt

private fun LocalDate.shortDate() = "$monthValue/$dayOfMonth"
private fun Int.durationText() = "${this / 60}时${this % 60}分"

@Composable
fun TrendsPage(owner: Account, host: SyncModel) {
    var days by remember(owner) { mutableStateOf<List<TrendDay>>(emptyList()) }
    var failure by remember(owner) { mutableStateOf("") }
    var weights by remember(owner) { mutableStateOf<Map<LocalDate, java.math.BigDecimal>?>(null) }
    var weightFailure by remember(owner) { mutableStateOf("") }
    val status by syncStatus.collectAsState()
    fun updateWeight(date: LocalDate, kg: java.math.BigDecimal?) {
        weightFailure = ""
        host.task("正在保存体重记录…", { weightFailure = it }) {
            host.authenticated(owner) { tokens, save ->
                if (kg == null) deleteWeight(date, tokens, save) else saveWeight(date, kg, tokens, save)
            }
            weights = if (kg == null) weights.orEmpty() - date else weights.orEmpty() + (date to kg)
        }
    }
    fun refresh() {
        failure = ""
        host.task("正在读取趋势…", { failure = it }) {
            weightFailure = ""
            try {
                weights = host.authenticated(owner) { tokens, save -> this.weights(tokens, save) }
            } catch (e: LoginRequired) {
                throw e
            } catch (e: java.io.IOException) {
                weightFailure = "体重读取失败，请刷新后重试。"
            }
            days = host.authenticated(owner) { tokens, save -> trends(tokens, save) }
        }
    }
    LaunchedEffect(owner, status.time) {
        snapshotFlow { host.busy }.first { !it }
        refresh()
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("趋势", Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                OutlinedButton(onClick = ::refresh, enabled = !host.busy) { Text("刷新") }
            }
            if (host.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (failure.isNotBlank()) Text(failure + if (days.isEmpty()) "" else " 下方为上次结果。",
                color = MaterialTheme.colorScheme.error)
        }
        item {
            if (weightFailure.isNotBlank()) Text(weightFailure, color = MaterialTheme.colorScheme.error)
            weights?.let { WeightPanel(it, host.busy, ::updateWeight) }
        }
        if (days.isEmpty()) return@LazyColumn
        item { WeeklyCard(WeekComparison(days)) }
        item {
            Text("最近 14 天", style = MaterialTheme.typography.titleLarge)
            Text("上海时间 · 缺失日留空，点图查看当天数值", style = MaterialTheme.typography.bodySmall)
        }
        item { TrendChart("睡眠时长", days, Color(0xFF5551A1),
            { it.sleepSeconds?.div(60.0) }, { it.roundToInt().durationText() }) }
        item { TrendChart("夜间心率", days, Color(0xFFAE475D),
            { it.heart }, { String.format(Locale.CHINA, "%.1f 次/分", it) }) }
        item { TrendChart("步数", days, Color(0xFF116653),
            { it.steps?.toDouble() }, { "${it.toLong()} 步" }) }
        item { TrendChart("训练量", days, Color(0xFF975219),
            { it.volumeKg?.toDouble() }, { "${it.toBigDecimal().stripTrailingZeros().toPlainString()} kg" }) }
    }
}

@Composable
private fun WeeklyCard(report: WeekComparison) {
    val now = report.current
    val last = report.previous
    fun Week.range() = "${days.first().date.shortDate()}–${days.last().date.shortDate()}"
    fun Week.load() = volume?.stripTrailingZeros()?.toPlainString() ?: "—"
    fun Week.distribution() = Tier.entries.joinToString(" / ") { (tiers[it] ?: 0).toString() }
        .takeIf { tiers.isNotEmpty() } ?: "—"
    val colors = MaterialTheme.colorScheme
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = colors.surface)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text("周报", style = MaterialTheme.typography.titleLarge)
            Text(report.summary(), color = colors.primary, style = MaterialTheme.typography.titleMedium)
            HorizontalDivider()
            WeekRow("记录", "本周至今", "上周")
            WeekRow("日期", now.range(), last.range())
            WeekRow("平均睡眠", now.meanMinutes?.durationText() ?: "—", last.meanMinutes?.durationText() ?: "—")
            WeekRow("训练次数", now.sessions?.toString() ?: "—", last.sessions?.toString() ?: "—")
            WeekRow("总容量 kg", now.load(), last.load())
            WeekRow("准备度¹", now.distribution(), last.distribution())
            Text("¹ 正常 / 减量 / 休息 / 未知（天），每天只取最新快照。",
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (now.missing + last.missing > 0) {
                Text("仅统计已有记录。本周缺 ${now.missing} 天，上周缺 ${last.missing} 天。完整日需有睡眠、训练或休息记录及可判断的准备度。",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun WeekRow(name: String, current: String, previous: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, Modifier.weight(0.9f), style = MaterialTheme.typography.bodyMedium)
        Text(current, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Text(previous, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun TrendChart(
    label: String, days: List<TrendDay>, color: Color, metric: (TrendDay) -> Double?, format: (Double) -> String,
) {
    DailyChart(label, days.map { it.date }, days.map(metric), color, format)
}

@Composable
internal fun DailyChart(
    label: String, days: List<LocalDate>, values: List<Double?>, color: Color, format: (Double) -> String,
) {
    var selected by remember(days) { mutableIntStateOf(days.lastIndex) }
    val colors = MaterialTheme.colorScheme
    fun point(i: Int) = "${days[i].shortDate()}  ${values[i]?.let(format) ?: "暂无记录"}"
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = colors.surface)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                Text(point(selected), color = color, style = MaterialTheme.typography.titleSmall)
            }
            val max = values.filterNotNull().maxOrNull()
            if (max == null) {
                Text("这 ${days.size} 天暂无记录", color = colors.onSurfaceVariant)
                return@Column
            }
            val min = values.filterNotNull().min()
            val span = max - min
            val description = values.indices.joinToString("，") { point(it) }
            Canvas(Modifier.fillMaxWidth().height(92.dp)
                .semantics { contentDescription = description }
                .pointerInput(days) {
                    detectTapGestures { tap ->
                        val step = (size.width - 16.dp.toPx()) / days.lastIndex
                        selected = ((tap.x - 8.dp.toPx()) / step).roundToInt().coerceIn(days.indices)
                    }
                }) {
                val pad = 8.dp.toPx()
                val dx = (size.width - pad * 2) / days.lastIndex
                for (f in listOf(0f, .5f, 1f)) {
                    val y = pad + f * (size.height - 2 * pad)
                    drawLine(colors.outlineVariant.copy(alpha = .5f), Offset(0f, y), Offset(size.width, y))
                }
                val x = pad + selected * dx
                drawLine(color.copy(alpha = .25f), Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
                var previous: Offset? = null
                values.forEachIndexed { index, value ->
                    if (value == null) {
                        previous = null
                    } else {
                        val fraction = if (span == 0.0) .5f else ((max - value) / span).toFloat()
                        val pos = Offset(pad + dx * index, pad + fraction * (size.height - pad * 2))
                        previous?.let { drawLine(color, it, pos, 2.dp.toPx()) }
                        drawCircle(color, if (selected == index) 5.dp.toPx() else 3.dp.toPx(), pos)
                        previous = pos
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(days.first().shortDate(), style = MaterialTheme.typography.bodySmall)
                Text(if (min == max) format(min) else "${format(min)} – ${format(max)}",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                Text(days.last().shortDate(), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
