package com.shibozhao.health.probe

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.LocalDate

data class ReadinessDay(val date: LocalDate, val versions: List<ReadinessSnapshot>) {
    val latest get() = versions.firstOrNull()
}

fun readinessTrend(snapshots: List<ReadinessSnapshot>, today: LocalDate): List<ReadinessDay> {
    val grouped = snapshots.groupBy { it.date }
    return List(14) { index ->
        val date = today.minusDays(index.toLong())
        ReadinessDay(date, grouped[date].orEmpty().sortedByDescending { it.id })
    }
}

class ReadinessHistoryModel(private val owner: Account, private val host: SyncModel) {
    var visible by mutableStateOf(false)
        private set
    var days by mutableStateOf<List<ReadinessDay>?>(null)
        private set
    var selected by mutableStateOf<ReadinessDay?>(null)
        private set
    var failure by mutableStateOf("")
        private set

    fun open() {
        if (host.busy) return
        visible = true
        days = null
    }

    fun refresh() {
        if (host.busy) return
        val today = trainingToday()
        failure = ""
        host.task("正在读取准备度趋势…", { failure = it }) {
            val snapshots = host.authenticated(owner) { tokens, save -> readinessHistory(today, tokens, save) }
            days = readinessTrend(snapshots, today)
            selected = days?.find { it.date == selected?.date }
        }
    }

    fun select(day: ReadinessDay) {
        if (host.busy) return
        selected = day
        failure = ""
    }

    fun recalculate() {
        val day = selected ?: return
        if (host.busy) return
        failure = ""
        host.task("正在重算 ${day.date}…", { failure = "重算未确认，请刷新核对。$it" }) {
            val fresh = host.authenticated(owner) { tokens, save -> recalculate(day.date, tokens, save) }
            val updated = day.copy(versions = listOf(fresh) + day.versions)
            days = days?.map { if (it.date == day.date) updated else it }
            selected = updated
        }
    }

    fun back() {
        if (host.busy) return
        failure = ""
        if (selected != null) selected = null else visible = false
    }
}
