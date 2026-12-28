package com.shibozhao.health.probe

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

class TodayModel(val owner: Account, private val host: SyncModel) {
    var data by mutableStateOf<TodayData?>(null)
        private set
    var draft by mutableStateOf<CheckinDraft?>(null)
    var failure by mutableStateOf("")
        private set

    fun refresh() = request(null, false)
    fun generate() = request(null, true)
    fun submit() {
        val current = draft ?: return
        if (!current.complete) return
        if (data?.date != trainingToday()) {
            refresh()
            return
        }
        request(current, false)
    }

    private fun request(submission: CheckinDraft?, generate: Boolean) {
        if (host.busy) return
        failure = ""
        val progress = when {
            submission != null -> "正在保存打卡并生成准备度…"
            generate -> "正在生成准备度…"
            else -> "正在读取今日数据…"
        }
        host.task(progress, { failure = it }) {
            val result = host.authenticated(owner) { tokens, save ->
                val response = if (submission != null) submitCheckin(submission, tokens, save)
                    else today(tokens, save, generate)
                if (response.checkin != null) Reminder(host.getApplication()).checked(response.date)
                response
            }
            if (data?.date != result.date || submission != null || draft == null) {
                draft = if (result.checkin == null) CheckinDraft() else null
            }
            data = result
        }
    }
}
