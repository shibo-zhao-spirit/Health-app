package com.shibozhao.health.probe

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Instant

class TrainingEditor(initial: TrainingDraft, private val started: Instant? = null) {
    var draft by mutableStateOf(initial)
        private set
    var error by mutableStateOf("")
        private set

    private fun change(update: MutableList<SetDraft>.() -> Unit) {
        draft = draft.copy(sets = draft.sets.toMutableList().apply(update))
        error = ""
    }

    fun append(id: Long) = change { add(SetDraft(id)) }
    fun update(index: Int, row: SetDraft) = change { set(index, row) }
    fun remove(index: Int) = change { removeAt(index) }
    fun insertAfter(index: Int, copy: Boolean) = change {
        val previous = get(index)
        add(index + 1, if (copy) previous.copy() else SetDraft(previous.exerciseId))
    }

    // 只给本次现场记录补上起止时间。第一次提交后保留结束时间，断网重试不延长训练。
    fun submission(now: Instant = Instant.now()): TrainingDraft? {
        error = draft.validationError().orEmpty()
        if (error.isNotEmpty()) return null
        if (started != null && draft.endAt == null) {
            val end = maxOf(now.wireTime(), started.plusMillis(1))
            draft = draft.copy(startAt = started.wireTime().toString(), endAt = end.wireTime().toString())
        }
        return draft
    }
}

class TrainingModel(val owner: Account, private val host: SyncModel, pending: TrainingDraft?) {
    val history = HistoryModel(this, host)
    var editor by mutableStateOf(pending?.let { TrainingEditor(it) })
        private set
    var catalog by mutableStateOf(emptyList<Exercise>())
        private set
    var referenceReady by mutableStateOf(false)
        private set
    private var previous by mutableStateOf<TrainingDraft?>(null)
    var notice by mutableStateOf("")
        private set
    var failure by mutableStateOf(if (pending == null) "" else "上次保存未确认，请核对后再重试。")
        private set

    fun start(type: TrainingType) {
        if (host.busy || editor != null) return
        reset()
        val now = Instant.now()
        val draft = TrainingDraft(type, now.atZone(zone).toLocalDate())
        editor = TrainingEditor(draft, now.takeUnless { type == TrainingType.REST })
        if (type == TrainingType.REST) save() else loadExercises()
    }

    internal suspend fun ensureCatalog() {
        if (catalog.isEmpty()) catalog = host.authenticated(owner) { pair, save -> exercises(pair, save) }
    }

    internal fun historyChanged() {
        previous = null
        referenceReady = false
        notice = ""
    }

    fun loadExercises() {
        val type = editor?.draft?.type ?: return
        if (editor?.draft?.endAt == null) failure = ""
        host.task("正在读取动作和上次训练…", { failure = it }) {
            ensureCatalog()
            previous = host.authenticated(owner) { pair, save -> latest(type, pair, save) }?.draft
            referenceReady = true
        }
    }

    fun reference(exerciseId: Long): String {
        if (!referenceReady) return "上次训练尚未加载"
        return exerciseReference(previous, exerciseId)
    }

    fun save() {
        if (host.busy) return
        val input = editor?.submission() ?: return
        failure = ""
        host.task("正在保存训练…", { failure = "尚未确认保存，已保留填写内容。$it" }) {
            host.pendingTraining(owner, input)
            host.authenticated(owner) { pair, save -> createTraining(input, pair, save) }
            host.pendingTraining(owner, null)
            reset()
            history.invalidate()
            notice = if (input.type == TrainingType.REST) "已保存休息日" else "已保存${input.type.label}训练 · ${input.sets.size} 组"
        }
    }

    fun abandon() = host.task("正在清除草稿…", { failure = it }) {
        host.pendingTraining(owner, null)
        reset()
    }

    private fun reset() {
        editor = null
        historyChanged()
        failure = ""
    }
}

fun exerciseReference(previous: TrainingDraft?, exerciseId: Long): String {
    val sets = previous?.sets?.filter { it.exerciseId == exerciseId }.orEmpty()
    if (sets.isEmpty()) return "上次无记录"
    return "上次  " + sets.joinToString(" · ") {
        "${it.weightKg} kg × ${it.reps}" + if (it.warmup) "（热身）" else ""
    }
}
