package com.shibozhao.health.probe

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import android.app.TimePickerDialog
import android.content.Intent
import android.provider.Settings
import java.time.LocalTime
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

internal const val PASSWORD_RULE = "新密码至少 10 个字符，含字母和数字，UTF-8 最多 72 字节。"

internal fun passwordError(old: String, next: String, confirmation: String): String? = when {
    old.isBlank() -> "请输入旧密码。"
    next.codePointCount(0, next.length) < 10 || next.toByteArray().size > 72 ||
        !next.codePoints().anyMatch(Character::isLetter) || !next.codePoints().anyMatch(Character::isDigit) -> PASSWORD_RULE
    next != confirmation -> "两次输入的新密码不一致。"
    else -> null
}

@Composable
internal fun SettingsPage(model: SyncModel, probe: () -> Unit, allowed: Boolean, request: () -> Unit) {
    // 密码随页面销毁，不写入 SavedState。
    var old by remember { mutableStateOf("") }
    var next by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    val error = passwordError(old, next, confirmation)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("设置", style = MaterialTheme.typography.headlineMedium)
        ReminderSettings(allowed, request)
        HorizontalDivider()
        Text("修改密码", style = MaterialTheme.typography.titleLarge)
        Text(PASSWORD_RULE)
        PasswordField("旧密码", old, !model.busy) { old = it }
        PasswordField("新密码", next, !model.busy) { next = it }
        PasswordField("确认新密码", confirmation, !model.busy) { confirmation = it }
        if (error != null && confirmation.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
        Text("修改后需要重新登录，其他设备的会话将在 15 分钟内失效。")
        Button(onClick = { model.changePassword(old, next) }, enabled = !model.busy && error == null) {
            Text("修改密码并重新登录")
        }
        if (model.message.isNotBlank()) Text(model.message)
        HorizontalDivider()
        TextButton(onClick = probe, enabled = !model.busy) { Text("探查 Health Connect 数据") }
    }
}

@Composable
private fun PasswordField(label: String, value: String, enabled: Boolean, update: (String) -> Unit) {
    OutlinedTextField(value, update, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        label = { Text(label) }, visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
}

@Composable
private fun ReminderSettings(allowed: Boolean, request: () -> Unit) {
    val context = LocalContext.current
    val reminder = remember(context) { Reminder(context) }
    var plan by remember { mutableStateOf(reminder.plan) }
    fun save(value: ReminderPlan) {
        plan = value
        reminder.update(value)
    }
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text("晨间打卡提醒", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        Switch(checked = plan.enabled, onCheckedChange = {
            save(plan.copy(enabled = it))
            if (it && !allowed) request()
        })
    }
    OutlinedButton(enabled = plan.enabled, onClick = {
        TimePickerDialog(context, { _, hour, minute -> save(plan.copy(time = LocalTime.of(hour, minute))) },
            plan.time.hour, plan.time.minute, true).show()
    }) { Text("每天 ${plan.time} · 上海时间  修改") }
    if (plan.enabled && !allowed) {
        Text("通知权限或晨间打卡通知类别已关闭，无法发送提醒。请手动打开今日页打卡。",
            color = MaterialTheme.colorScheme.error)
        TextButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
        }) { Text("前往系统通知设置") }
    } else if (plan.enabled) {
        Text("当天已打卡就不提醒。系统省电模式可能延迟送达。")
    }
}
