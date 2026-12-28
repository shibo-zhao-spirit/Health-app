package com.shibozhao.health.probe

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.*
import java.io.IOException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal const val OPEN_CHECKIN = "com.shibozhao.health.probe.OPEN_CHECKIN"
private const val ALARM = "com.shibozhao.health.probe.REMIND"
private const val CHANNEL = "morning-checkin"
private const val NOTICE = 730

internal data class ReminderPlan(val enabled: Boolean = true, val time: LocalTime = LocalTime.of(7, 30)) {
    fun next(now: ZonedDateTime): ZonedDateTime? {
        if (!enabled) return null
        val target = now.with(time)
        return if (target.isAfter(now)) target else target.plusDays(1)
    }

    fun due(now: ZonedDateTime, target: Long, checked: String?, sent: String?): Boolean {
        val date = now.toLocalDate()
        val expected = date.atTime(time).atZone(now.zone)
        return enabled && expected.toInstant().toEpochMilli() == target && !now.isBefore(expected) &&
            date.toString() != checked && date.toString() != sent
    }
}

internal class Reminder(private val context: Context) {
    private val prefs = context.getSharedPreferences("morning", Context.MODE_PRIVATE)
    private val notifications = requireNotNull(context.getSystemService(NotificationManager::class.java))
    private val alarms = requireNotNull(context.getSystemService(AlarmManager::class.java))
    val plan get() = ReminderPlan(prefs.getBoolean("enabled", true),
        LocalTime.parse(prefs.getString("time", "07:30")!!))

    fun allowed(): Boolean {
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "晨间打卡", NotificationManager.IMPORTANCE_DEFAULT))
        return notifications.areNotificationsEnabled() &&
            notifications.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun update(value: ReminderPlan) {
        prefs.edit().putBoolean("enabled", value.enabled).putString("time", value.time.toString()).apply()
        notifications.cancel(NOTICE)
        schedule()
    }

    fun checked(date: LocalDate) {
        prefs.edit().putString("checked", date.toString()).apply()
        notifications.cancel(NOTICE)
    }

    fun resetDay() {
        prefs.edit().remove("checked").remove("sent").apply()
        notifications.cancel(NOTICE)
    }

    private fun alarm(target: Long) = PendingIntent.getBroadcast(context, NOTICE,
        Intent(context, ReminderReceiver::class.java).setAction(ALARM).putExtra("target", target),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun cancel() {
        alarms.cancel(alarm(0))
        notifications.cancel(NOTICE)
    }

    fun schedule() {
        val target = plan.next(ZonedDateTime.now(zone))?.toInstant()?.toEpochMilli() ?: return cancel()
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, target, alarm(target))
    }

    fun due(target: Long) = plan.due(ZonedDateTime.now(zone), target,
        prefs.getString("checked", null), prefs.getString("sent", null)) && allowed()

    fun show(target: Long) {
        if (!due(target)) return
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val open = Intent(context, SyncActivity::class.java).setAction(OPEN_CHECKIN)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val intent = PendingIntent.getActivity(context, NOTICE, open, PendingIntent.FLAG_IMMUTABLE)
        val notice = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle("晨间打卡").setContentText("记录今天的疲劳、酸痛和睡眠感受。")
            .setAutoCancel(true).setContentIntent(intent)
            .setTimeoutAfter(trainingToday().plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - System.currentTimeMillis())
            .build()
        try {
            notifications.notify(NOTICE, notice)
            prefs.edit().putString("sent", trainingToday().toString()).apply()
        } catch (_: SecurityException) {
            // 权限在检查后被撤回，设置页恢复前台时重新核对。
        }
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Reminder(context).schedule()
        if (intent.action != ALARM) return
        val target = intent.getLongExtra("target", 0)
        val work = OneTimeWorkRequestBuilder<ReminderWorker>().setInputData(workDataOf("target" to target)).build()
        WorkManager.getInstance(context).enqueueUniqueWork("morning-$target", ExistingWorkPolicy.KEEP, work)
    }
}

class ReminderWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val reminder = Reminder(applicationContext)
        val target = inputData.getLong("target", 0)
        sessionLock.withLock {
            if (!reminder.due(target)) return@withLock
            val store = SyncStore(applicationContext)
            val (owner, tokens) = store.login() ?: return@withLock
            try {
                val today = SyncApi(owner.address, 5).today(tokens, { store.saveLogin(owner, it) })
                if (today.checkin != null) reminder.checked(today.date)
            } catch (_: LoginRequired) {
                return@withLock
            } catch (_: IOException) {
                // 离线时仍可按本机最后确认的打卡日期提醒。
            }
            reminder.show(target)
        }
        Result.success()
    }
}
