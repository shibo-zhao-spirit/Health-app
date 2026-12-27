package com.shibozhao.health.probe

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.health.connect.client.HealthConnectClient
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.GeneralSecurityException
import javax.net.ssl.SSLException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class SyncModel(app: Application) : AndroidViewModel(app) {
    private val store = SyncStore(app)
    var savedAddress by mutableStateOf("")
        private set
    var account by mutableStateOf<Account?>(null)
        private set
    var training by mutableStateOf<TrainingModel?>(null)
        private set
    var today by mutableStateOf<TodayModel?>(null)
        private set
    var pendingId by mutableStateOf<String?>(null)
        private set
    var result by mutableStateOf<UploadResult?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf("")
        private set

    init {
        task("正在读取本机配置…") {
            savedAddress = io { store.address }
            val previous = io {
                try {
                    store.login()?.first
                } catch (_: Exception) {
                    store.forgetLogin()
                    null
                }
            }
            if (previous != null) openAccount(previous)
        }
    }

    private suspend fun <T> io(block: suspend () -> T) = withContext(Dispatchers.IO) { block() }

    internal fun task(progress: String, onError: ((String) -> Unit)? = null, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = progress
        viewModelScope.launch {
            try {
                action()
                message = ""
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
                onError?.invoke("请重新登录后重试。")
                account = null
                result = null
                pendingId = null
                message = "会话已失效，请用原地址和账号重新登录，再重试未完成的操作。"
                io { store.forgetLogin() }
            } catch (e: Exception) {
                val reason = when (e) {
                    is PermissionChanged -> "原批次包含已撤权的数据。请恢复授权后重试，或放弃原批次重新读取。"
                    is HttpFailure -> when (e.status) {
                        401 -> "登录失败，请检查用户名和密码。"
                        429 -> "请求过于频繁，请稍后再试。"
                        409 -> "批次 ID 冲突，请放弃原批次后重新读取。"
                        400 -> "请求被拒绝（HTTP 400），请检查服务端契约。"
                        else -> "服务器返回 HTTP ${e.status}。请核对地址和服务状态。"
                    }
                    is SocketTimeoutException -> "网络超时。"
                    is SSLException -> "HTTPS 连接验证失败，请检查证书和域名。"
                    is GeneralSecurityException -> "本机加密存储不可用，请检查设备。"
                    is IOException -> "连接或存储失败，请检查网络、地址和设备空间。"
                    else -> "操作失败（${e.javaClass.simpleName}），请核对服务地址、响应及健康权限。"
                }
                if (onError == null) message = reason else {
                    message = ""
                    onError(reason)
                }
            } finally {
                busy = false
            }
        }
    }

    private suspend fun openAccount(owner: Account) {
        // 失效后原账号重新登录可接着填写，换账号或服务器时不得复用旧草稿。
        if (training?.owner != owner) {
            training = TrainingModel(owner, this, io { store.pendingTraining(owner) })
        }
        if (today?.owner != owner) today = TodayModel(owner, this)
        account = owner
        pendingId = io { store.retry(owner)?.id }
    }

    internal suspend fun pendingTraining(owner: Account, draft: TrainingDraft?) = io {
        if (draft == null) store.discardTraining() else store.keepTraining(owner, draft)
    }

    // 所有受保护的调用串行执行。每次重新读取令牌，以使用上一请求可能轮换的新令牌。
    internal suspend fun <T> authenticated(
        owner: Account, call: SyncApi.(Tokens, (Tokens) -> Unit) -> T,
    ): T = io {
        val (current, pair) = store.login() ?: throw LoginRequired()
        if (current != owner) throw LoginRequired()
        SyncApi(owner.address).call(pair) { rotated -> store.saveLogin(owner, rotated) }
    }

    fun save(input: String, credentials: Pair<String, String>? = null) {
        val server = try { serverAddress(input) } catch (_: IllegalArgumentException) {
            message = "请输入完整的 HTTPS 地址或局域网 HTTP 地址，不含路径、账号和查询参数。"
            return
        }
        task(if (credentials == null) "正在保存…" else "正在登录…") {
            io { store.saveAddress(server) }
            savedAddress = server
            if (credentials != null) {
                val owner = Account(server, credentials.first)
                io {
                    val pair = SyncApi(server).login(owner.username, credentials.second)
                    store.saveLogin(owner, pair)
                }
                openAccount(owner)
            }
        }
    }

    fun signOut() = task("正在清除本机会话…") {
        io {
            store.forgetLogin()
            store.discard()
            store.discardTraining()
        }
        result = null
        pendingId = null
        account = null
        training = null
        today = null
    }

    fun discard() = task("正在清除本机重试副本…") {
        io { store.discard() }
        pendingId = null
    }

    fun upload(retry: Boolean) {
        val owner = account ?: return
        if (retry != (pendingId != null)) return
        task(if (retry) "正在核对原批次…" else "正在读取 Gadgetbridge 最近 7 天的数据…") {
            result = null
            val batch = io {
                val client = HealthConnectClient.getOrCreate(getApplication<Application>())
                if (retry) {
                    val original = requireNotNull(store.retry(owner))
                    val granted = client.permissionController.getGrantedPermissions()
                    if (!canReplay(original, granted)) throw PermissionChanged()
                    original
                } else {
                    buildBatch(client.readSyncDays(), store.deviceId) { store.revision(owner, it) }
                        .also { store.keep(owner, it) }
                }
            }
            pendingId = batch.id
            message = "正在上传批次 ${batch.id}"
            val response = authenticated(owner) { pair, save -> upload(batch, pair, save) }
            io { store.confirm(owner, response) }
            result = response
            pendingId = null
        }
    }
}

private class PermissionChanged : Exception()
