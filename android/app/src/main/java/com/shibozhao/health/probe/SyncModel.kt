package com.shibozhao.health.probe

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.snapshotFlow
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
    internal val sync = HealthSync(app)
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

    private suspend fun <T> io(block: suspend () -> T) = withContext(Dispatchers.IO) { sessionLock.withLock { block() } }

    internal fun task(progress: String, onError: ((String) -> Unit)? = null, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = progress
        viewModelScope.launch {
            try {
                action()
                if (message == progress) message = ""
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
                onError?.invoke("请重新登录后重试。")
                account = null
                result = null
                message = "会话已失效，请用原地址和账号重新登录，再重试未完成的操作。"
                io { store.forgetLogin() }
            } catch (e: Exception) {
                val reason = when (e) {
                    is PermissionChanged -> "原批次包含已撤权的数据。请恢复授权后重试，或放弃原批次重新读取。"
                    is HttpFailure -> when (e.status) {
                        401 -> "登录失败，请检查用户名和密码。"
                        423 -> "连续登录失败 5 次，已锁定 15 分钟，请稍后重试。"
                        429 -> "请求过于频繁，请稍后再试。"
                        409 -> "批次 ID 冲突，请放弃原批次后重新读取。"
                        400 -> when (e.code) {
                            "WRONG_PASSWORD" -> "旧密码不正确。"
                            "WEAK_PASSWORD" -> PASSWORD_RULE
                            else -> "请求被拒绝（HTTP 400），请检查服务端契约。"
                        }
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
        Reminder(getApplication()).schedule()
        io { store.publish(owner) }
        syncStatus.value.pending.forEach(sync::retryWhenConnected)
    }

    internal suspend fun pendingTraining(owner: Account, draft: TrainingDraft?) = io {
        if (draft == null) store.discardTraining() else store.keepTraining(owner, draft)
    }

    // 等待解释期间不占用全局任务或会话锁。只有令牌读取与轮换需要串行。
    internal suspend fun explain(owner: Account, id: Long): String? = withContext(Dispatchers.IO) {
        val api = SyncApi(owner.address, 8)
        val access = io { store.authenticatedOwner(owner).access }
        try {
            api.explain(id, access)
        } catch (e: HttpFailure) {
            if (e.status != 401) throw e
            val next = io {
                val current = store.authenticatedOwner(owner)
                if (current.access != access) current
                else api.rotate(current) { store.saveLogin(owner, it) }
            }
            api.explain(id, next.access)
        }
    }

    // 其他受保护的调用串行执行。每次重新读取令牌，以使用上一请求可能轮换的新令牌。
    internal suspend fun <T> authenticated(
        owner: Account, call: SyncApi.(Tokens, (Tokens) -> Unit) -> T,
    ): T = io {
        val pair = store.authenticatedOwner(owner)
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

    fun changePassword(old: String, next: String) = task("正在修改密码…") {
        val owner = account ?: return@task
        authenticated(owner) { tokens, save ->
            changePassword(old, next, tokens, save)
            store.forgetLogin()
        }
        result = null
        account = null
        training = null
        today = null
        message = "密码已修改，请用新密码重新登录。"
    }

    fun signOut() = task("正在清除本机会话…") {
        io {
            store.forgetLogin()
            store.clearSync()
            sync.schedule(false)
            store.discardTraining()
        }
        result = null
        account = null
        training = null
        today = null
    }

    fun discard(id: String) = task("正在清除本机重试副本…") {
        val owner = account ?: return@task
        io { store.discard(owner, id) }
    }

    fun upload(id: String?) {
        val owner = account ?: return
        task(if (id != null) "正在核对原批次…" else "正在读取 Gadgetbridge 最近 7 天的数据…") {
            result = null
            result = sync.run(if (id == null) Trigger.MANUAL else Trigger.REPLAY, owner, id)
        }
    }

    internal suspend fun automatic(owner: Account, trigger: Trigger) {
        try {
            val response = sync.run(trigger, owner) ?: return
            snapshotFlow { busy }.first { !it }
            if (account == owner) {
                result = response
                today?.refresh()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // HealthSync persisted the failure for the Today card.
        }
    }
}
