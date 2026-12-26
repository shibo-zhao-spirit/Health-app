package com.shibozhao.health.probe

import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime

data class TrainingSummary(val session: RecordedSession, val workingSets: Int, val volumeKg: BigDecimal)

fun historyStart(today: LocalDate): LocalDate = today.minusDays(29)

fun trainingHistory(sessions: List<RecordedSession>, today: LocalDate): List<TrainingSummary> {
    val dates = historyStart(today)..today
    // 与后端顺序一致。同日比较实际时刻，未填开始时间的记录排在最后。
    val latestFirst = compareByDescending<RecordedSession> { it.draft.date }
        .thenByDescending { it.draft.startAt?.let { time -> OffsetDateTime.parse(time).toInstant() } }
        .thenByDescending { it.id }
    return sessions.filter { it.draft.date in dates }.sortedWith(latestFirst).map { session ->
        val working = session.draft.sets.filterNot { it.warmup }
        val volume = working.sumOf { it.weightKg.toBigDecimal() * it.reps.toBigDecimal() }
        TrainingSummary(session, working.size, volume)
    }
}

fun suggestedType(latest: TrainingType?): TrainingType = when (latest) {
    null, TrainingType.REST -> TrainingType.PUSH
    TrainingType.PUSH -> TrainingType.PULL
    TrainingType.PULL -> TrainingType.LEGS_ABS
    TrainingType.LEGS_ABS -> TrainingType.REST
}

fun formatVolume(kg: BigDecimal): String = kg.stripTrailingZeros().toPlainString()
