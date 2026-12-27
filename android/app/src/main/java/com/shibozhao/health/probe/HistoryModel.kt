package com.shibozhao.health.probe

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.LocalDate

class HistoryModel(private val training: TrainingModel, private val host: SyncModel) {
    val readiness = ReadinessHistoryModel(training.owner, host)
    var visible by mutableStateOf(false)
        private set
    var rows by mutableStateOf<List<TrainingSummary>?>(null)
        private set
    var latest by mutableStateOf<RecordedSession?>(null)
        private set
    var requestedFor by mutableStateOf<LocalDate?>(null)
        private set
    var selected by mutableStateOf<TrainingSummary?>(null)
        private set
    var editor by mutableStateOf<TrainingEditor?>(null)
        private set
    var failure by mutableStateOf("")
        private set
    var notice by mutableStateOf("")
        private set

    fun invalidate() {
        requestedFor = null
        rows = null
        latest = null
        failure = ""
        notice = ""
    }

    fun refresh() {
        if (host.busy || selected != null) return
        val today = trainingToday()
        requestedFor = today
        failure = ""
        host.task("正在读取训练记录…", { failure = it }) {
            val recent = host.authenticated(training.owner) { pair, save ->
                trainingRange(historyStart(today), today, pair, save)
            }
            val summaries = trainingHistory(recent, today)
            // 停练超过 30 天仍保留轮转位置，避免读取全部历史。
            latest = summaries.firstOrNull()?.session ?: host.authenticated(training.owner) { pair, save ->
                latest(null, pair, save)
            }
            rows = summaries
        }
    }

    fun open() {
        if (host.busy) return
        visible = true
        notice = ""
        refresh()
    }

    fun select(summary: TrainingSummary) {
        if (host.busy) return
        selected = summary
        notice = ""
        failure = ""
        if (summary.session.draft.sets.isNotEmpty() && training.catalog.isEmpty()) loadNames()
    }

    fun loadNames() {
        failure = ""
        host.task("正在读取动作名称…", { failure = it }) { training.ensureCatalog() }
    }

    fun edit() {
        val session = selected?.session ?: return
        if (host.busy || session.draft.type == TrainingType.REST) return
        editor = TrainingEditor(session.draft)
        failure = ""
    }

    fun back() {
        if (host.busy) return
        when {
            editor != null -> editor = null
            selected != null -> selected = null
            else -> {
                visible = false
                if (failure.isNotBlank()) requestedFor = null
            }
        }
        failure = ""
        notice = ""
    }

    fun save() {
        if (host.busy) return
        val session = selected?.session ?: return
        val input = editor?.submission() ?: return
        failure = ""
        host.task("正在保存修正…", { failure = "修正未确认，编辑内容已保留。$it" }) {
            host.authenticated(training.owner) { pair, save -> updateTraining(session.id, input, pair, save) }
            changed("已更新训练记录")
        }
    }

    fun delete() {
        if (host.busy) return
        val session = selected?.session ?: return
        failure = ""
        host.task("正在删除训练…", { failure = "删除未确认。$it" }) {
            host.authenticated(training.owner) { pair, save -> deleteTraining(session.id, pair, save) }
            changed("已删除训练记录")
        }
    }

    private fun changed(message: String) {
        editor = null
        selected = null
        training.historyChanged()
        invalidate()
        notice = message
    }
}
