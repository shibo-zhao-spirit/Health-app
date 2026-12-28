package com.shibozhao.health.probe

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val PURPOSE = "读取最近 7 个自然日的步数、距离、活动消耗、基础代谢、心率和睡眠。" +
    "手动、打开应用补同步及授权后每 6 小时后台同步时向你配置的服务器发送 Gadgetbridge 的日指标、心率样本和睡眠记录，" +
    "本机加密保留最多三份未确认批次供联网重试。可在 Health Connect 撤销授权。" +
    "本地探查另可查看原始总消耗，探查结果不上传。探查未授权项时只试读 1 条，显示数量或异常。"

class RationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Column(Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp)) {
                    Text("数据用途与隐私", style = MaterialTheme.typography.headlineSmall)
                    Text(PURPOSE, modifier = Modifier.padding(vertical = 16.dp))
                    Button(onClick = { finish() }) { Text("返回") }
                }
            }
        }
    }
}

class MainActivity : ComponentActivity() {
    private var job: Job? = null
    private var busy by mutableStateOf(false)
    private var status by mutableStateOf("")
    private var granted by mutableStateOf<Set<String>?>(null)
    private var report by mutableStateOf<Report?>(null)
    private var previous = emptyMap<Kind, IdIndex>()
    private var requested = false

    private val request = registerForActivityResult(
        PermissionController.createRequestPermissionResultContract()
    ) {
        // onResume rechecks the provider, including partial grants and dismissals.
        requested = true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    ProbeScreen(
                        purpose = PURPOSE,
                        granted = granted,
                        busy = busy,
                        status = status,
                        report = report,
                        authorize = { launchSafely { request.launch(permissions - granted.orEmpty()) } },
                        settings = { launchSafely { startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)) } },
                        read = { refresh(read = granted != null) },
                    )
                }
            }
        }
    }

    private fun launchSafely(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            status = "无法打开，请从系统设置进入 Health Connect。\n${e.description()}"
        }
    }

    override fun onResume() {
        super.onResume()
        refresh(read = false)
    }

    override fun onPause() {
        job?.cancel()
        super.onPause()
    }

    private fun refresh(read: Boolean) {
        job?.cancel()
        busy = true
        status = if (read) "正在分页读取…" else "正在核对权限…"
        if (read) report = null
        job = lifecycleScope.launch {
            try {
                when (HealthConnectClient.getSdkStatus(this@MainActivity)) {
                    HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED ->
                        return@launch unavailable("请安装或更新 Health Connect，然后返回。")
                    HealthConnectClient.SDK_AVAILABLE -> Unit
                    else -> return@launch unavailable("此设备或当前用户无法使用 Health Connect。")
                }
                val client = HealthConnectClient.getOrCreate(this@MainActivity)
                val current = client.permissionController.getGrantedPermissions().intersect(permissions)
                val removed = granted.orEmpty() - current
                if (current != granted) {
                    report = null
                    previous = previous.filterKeys { it.permission in current }
                }
                granted = current
                status = when {
                    removed.isNotEmpty() -> "已撤销或失去权限 · " +
                        Kind.entries.filter { it.permission in removed }.joinToString { it.label }
                    requested && current != permissions -> "存在未同意或取消的权限，可点读取查看返回。"
                    else -> ""
                }
                requested = false
                if (read) {
                    val baseline = previous
                    val result = withContext(Dispatchers.IO) { client.probe(current, baseline) }
                    if (client.permissionController.getGrantedPermissions().intersect(permissions) != current) {
                        return@launch unavailable("读取中权限已变化，已丢弃结果。请重新检查。")
                    }
                    report = result
                    previous = result.sections.mapNotNull { (kind, section) ->
                        section.index?.let { kind to it }
                    }.toMap()
                }
            } catch (e: Exception) {
                unavailable(e.description())
            } finally {
                if (isActive) busy = false
            }
        }
    }

    private fun unavailable(reason: String) {
        granted = null
        report = null
        previous = emptyMap()
        status = reason
    }
}
