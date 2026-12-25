package com.shibozhao.health.probe

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class SyncActivity : ComponentActivity() {
    private val model by viewModels<SyncModel>()
    private var granted by mutableStateOf<Set<String>?>(null)
    private var notice by mutableStateOf("")
    private var checking: Job? = null
    private val permissionsRequest = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) { checkPermissions() }

    override fun onResume() {
        super.onResume()
        checkPermissions()
    }

    private fun checkPermissions() {
        checking?.cancel()
        checking = lifecycleScope.launch {
            granted = null
            notice = "正在核对健康权限…"
            try {
                if (HealthConnectClient.getSdkStatus(this@SyncActivity) != HealthConnectClient.SDK_AVAILABLE) {
                    notice = "Health Connect 不可用，请安装或更新后返回。"
                    return@launch
                }
                val client = HealthConnectClient.getOrCreate(this@SyncActivity)
                granted = client.permissionController.getGrantedPermissions()
                notice = ""
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                notice = "无法核对权限，请检查 Health Connect 后返回。"
            }
        }
    }

    private fun open(action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
            notice = "打开失败，请从系统设置进入 Health Connect。"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    SyncPage(model, granted, notice,
                        request = { open { permissionsRequest.launch(syncTypes.keys - granted.orEmpty()) } },
                        settings = { open { startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)) } },
                        probe = { startActivity(Intent(this, MainActivity::class.java)) })
                }
            }
        }
    }
}

@Composable
private fun SyncPage(
    model: SyncModel, granted: Set<String>?, notice: String,
    request: () -> Unit, settings: () -> Unit, probe: () -> Unit,
) {
    val owner = model.account
    val busy = model.busy
    val pending = model.pendingId
    var address by remember(model.savedAddress) { mutableStateOf(model.savedAddress) }
    var username by remember(owner) { mutableStateOf("") }
    var password by remember(owner) { mutableStateOf("") }
    var confirm by remember { mutableStateOf<String?>(null) }
    if (confirm != null) {
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (confirm == "logout") "清除本机登录？" else "放弃原批次？") },
            text = { Text("会清除本机未确认批次，无法再按原请求重试。服务端已收到的数据不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    if (confirm == "logout") model.signOut() else model.discard()
                    confirm = null
                }) { Text("确认") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
        )
    }
    LazyColumn(
        Modifier.safeDrawingPadding().imePadding().padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(vertical = 18.dp),
    ) {
        item {
            Text(if (owner == null) "登录健康服务" else "手动同步", style = MaterialTheme.typography.headlineMedium)
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
            if (model.message.isNotBlank()) {
                Text(model.message, color = if (busy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            }
        }
        if (owner == null) {
            item {
                OutlinedTextField(address, { address = it }, Modifier.fillMaxWidth(), enabled = !busy,
                    label = { Text("后端地址（含 http:// 或 https://）") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), singleLine = true)
                Text("局域网填 IP 和端口，cpolar 填 HTTPS 域名。请确认是你自己的服务。")
                if (address.trim().startsWith("http:", true)) {
                    Text("HTTP 明文传输密码、令牌和健康数据，仅限受信任的局域网。", color = MaterialTheme.colorScheme.error)
                }
                TextButton(onClick = { model.save(address) }, enabled = !busy && address.isNotBlank()) {
                    Text(if (model.savedAddress == address && address.isNotEmpty()) "地址已保存" else "保存地址")
                }
            }
            item {
                OutlinedTextField(username, { username = it }, Modifier.fillMaxWidth(), enabled = !busy,
                    label = { Text("用户名") }, singleLine = true)
                OutlinedTextField(password, { password = it }, Modifier.fillMaxWidth(), enabled = !busy,
                    label = { Text("密码") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                Button(
                    onClick = {
                        model.save(address, username to password)
                        password = ""
                    },
                    enabled = !busy && address.isNotBlank() && username.isNotBlank() && password.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("登录") }
            }
        } else {
            item {
                Text("${owner.username} · ${owner.address}")
                TextButton(onClick = { confirm = "logout" }, enabled = !busy) { Text("清除本机登录 / 更换地址") }
                Text("仅上传 $GADGETBRIDGE", style = MaterialTheme.typography.bodySmall)
                Text("上海时间 · 今天至当前时刻及前六天。未授权的指标单独跳过。")
            }
            item {
                val missing = syncTypes.filterKeys { it !in granted.orEmpty() }
                if (notice.isNotBlank()) Text(notice)
                if (granted != null) {
                    Text(if (missing.isEmpty()) "6 项权限已授权" else "缺少权限 · ${missing.values.joinToString()}")
                }
                Row {
                    OutlinedButton(onClick = request, enabled = !busy && granted != null && missing.isNotEmpty()) {
                        Text("申请缺少的权限")
                    }
                    TextButton(onClick = settings, enabled = !busy) { Text("权限设置") }
                }
            }
            item {
                if (pending != null) Text("未确认批次\n$pending")
                Button(onClick = { model.upload(retry = pending != null) },
                    enabled = !busy && granted != null, modifier = Modifier.fillMaxWidth()) {
                    Text(if (pending == null) "读取 7 天并上传" else "重试原批次（不重新读取）")
                }
                if (pending != null && !busy) {
                    TextButton(onClick = { confirm = "discard" }) { Text("放弃原批次") }
                }
            }
            model.result?.let { result ->
                item {
                    val applied = result.results.count { it.status == "APPLIED" }
                    Text("${result.status} · ${if (result.duplicate) "重复批次回放" else "已收到回执"}",
                        style = MaterialTheme.typography.titleLarge)
                    Text(result.batchId, style = MaterialTheme.typography.bodySmall)
                    Text("范围 · 应用 $applied / 跳过 ${result.results.size - applied}")
                    Text("记录 · 新增 ${result.inserted} / 更新 ${result.updated} / 删除 ${result.deleted} / 跳过 ${result.skipped}")
                    if (result.results.any { it.code == "REVISION_CONFLICT" }) {
                        Text("已保存服务端版本。请再次点读取并上传，以新批次提交冲突范围。")
                    }
                    if (result.results.any { it.key.metric == "total_kcal" && it.code == "PARTIAL" }) {
                        Text("总消耗缺少可靠的基础代谢或活动消耗，已跳过。")
                    }
                }
                items(result.results) { scope ->
                    HorizontalDivider()
                    Text("${scope.key.date}   ${scope.key.metric}", style = MaterialTheme.typography.titleMedium)
                    Text("${scope.status} ${scope.code} · 提交 ${scope.count} 条 · revision ${scope.revision}",
                        color = if (scope.status == "APPLIED") MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item { TextButton(onClick = probe, enabled = !busy) { Text("打开 M2.4 本地探查（不上传）") } }
    }
}
