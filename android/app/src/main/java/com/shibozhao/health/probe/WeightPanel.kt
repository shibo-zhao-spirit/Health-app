package com.shibozhao.health.probe

import android.app.DatePickerDialog
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

internal class WeightSummary(today: LocalDate, records: Map<LocalDate, BigDecimal>) {
    private fun week(end: LocalDate) = (0L..6L).mapNotNull { records[end.minusDays(it)] }
    private fun mean(values: List<BigDecimal>): BigDecimal? = if (values.isEmpty()) null
        else values.reduce(BigDecimal::add).divide(values.size.toBigDecimal(), MathContext.DECIMAL64)
    private val recent = week(today)
    private val prior = week(today.minusDays(7))
    val count = recent.size
    val previousCount = prior.size
    private val current = mean(recent)
    private val previous = mean(prior)
    val average = current?.setScale(1, RoundingMode.HALF_UP)
    val difference = if (current == null || previous == null) null
        else (current - previous).setScale(1, RoundingMode.HALF_UP)
}

internal fun parseWeight(text: String): BigDecimal? {
    if (!Regex("""[0-9]{2,3}(\.[0-9])?""").matches(text)) return null
    return text.toBigDecimal().takeIf { it >= 30.toBigDecimal() && it <= 200.toBigDecimal() }?.setScale(1)
}

@Composable
internal fun WeightPanel(
    records: Map<LocalDate, BigDecimal>, busy: Boolean, update: (LocalDate, BigDecimal?) -> Unit,
) {
    val today = trainingToday()
    val context = LocalContext.current
    val summary = WeightSummary(today, records)
    var date by remember(today) { mutableStateOf(today) }
    var input by remember(date, records[date]) { mutableStateOf(records[date]?.toPlainString().orEmpty()) }
    var confirm by remember(date) { mutableStateOf(false) }
    val kg = parseWeight(input)
    val days = List(90) { today.minusDays(89L - it) }
    val delta = summary.difference?.let { String.format(Locale.CHINA, "%+.1f kg", it) } ?: "—"
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        DailyChart("体重 · 90 天", days, days.map { records[it]?.toDouble() }, Color(0xFF236C94),
            { String.format(Locale.CHINA, "%.1f kg", it) })
        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("7 日均值  ${summary.average?.let { "$it kg" } ?: "—"}    较前 7 日  $delta",
                    style = MaterialTheme.typography.titleMedium)
                Text("近 7 天记录 ${summary.count} 天，前 7 天记录 ${summary.previousCount} 天。缺失日不计入均值。",
                    style = MaterialTheme.typography.bodySmall)
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("记录体重", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(enabled = !busy, onClick = {
                        val picker = DatePickerDialog(context, { _, y, m, d -> date = LocalDate.of(y, m + 1, d) },
                            date.year, date.monthValue - 1, date.dayOfMonth)
                        fun LocalDate.millis() = atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                        picker.datePicker.minDate = days.first().millis()
                        picker.datePicker.maxDate = today.millis()
                        picker.show()
                    }) { Text("$date  选日期") }
                }
                OutlinedTextField(input, { input = it.replace(',', '.') }, Modifier.fillMaxWidth(),
                    enabled = !busy, singleLine = true, isError = input.isNotEmpty() && kg == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    label = { Text("体重（kg）") }, supportingText = { Text("30–200 kg，最多一位小数") })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !busy && kg != null && kg != records[date],
                        onClick = { kg?.let { update(date, it) } }) {
                        Text(if (date in records) "修正记录" else "保存记录")
                    }
                    if (date in records) TextButton(enabled = !busy, onClick = { confirm = true }) { Text("删除记录") }
                }
                Text("仅用于展示趋势，不参与准备度评分。", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false },
        title = { Text("删除 $date 的体重记录？") },
        confirmButton = { TextButton(enabled = !busy, onClick = { confirm = false; update(date, null) }) { Text("删除") } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } })
}
