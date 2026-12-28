package com.shibozhao.health.probe

import android.content.Context
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
import androidx.work.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

const val BACKGROUND_READ = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND

fun HealthConnectClient.supportsBackground() =
    features.getFeatureStatus(HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND) ==
        HealthConnectFeatures.FEATURE_STATUS_AVAILABLE

internal class PermissionChanged : Exception()

internal enum class Trigger { OPEN, PERIODIC, NETWORK, MANUAL, REPLAY }

internal class HealthSync(private val context: Context) {
    private val store = SyncStore(context)
    private val work get() = WorkManager.getInstance(context)

    fun schedule(enabled: Boolean) {
        val name = "health-periodic"
        if (!enabled) {
            work.cancelUniqueWork(name)
            return
        }
        val periodic = PeriodicWorkRequestBuilder<HealthSyncWorker>(6, TimeUnit.HOURS)
            .setInitialDelay(6, TimeUnit.HOURS).build()
        work.enqueueUniquePeriodicWork(name, ExistingPeriodicWorkPolicy.KEEP, periodic)
    }

    fun retryWhenConnected(id: String) {
        val request = OneTimeWorkRequestBuilder<HealthSyncWorker>()
            .setInputData(workDataOf("batch" to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(15, TimeUnit.SECONDS)
            .build()
        work.enqueueUniqueWork("health-retry-$id", ExistingWorkPolicy.KEEP, request)
    }

    suspend fun run(trigger: Trigger, expected: Account? = null, id: String? = null): UploadResult? =
        withContext(Dispatchers.IO) {
            sessionLock.withLock {
                val owner = store.login()?.first ?: return@withLock null
                if (expected != null && owner != expected) return@withLock null
                val pending = store.queue(owner)
                store.publish(owner, pending)
                if (id != null && pending.items.none { it.id == id }) return@withLock null
                val fresh = when (trigger) {
                    Trigger.OPEN -> dueOnOpen(System.currentTimeMillis(), syncStatus.value.time)
                    Trigger.NETWORK, Trigger.REPLAY -> false
                    else -> true
                }
                if (!fresh && pending.items.isEmpty()) return@withLock null
                try {
                    val client = HealthConnectClient.getOrCreate(context)
                    val permissions = client.permissionController.getGrantedPermissions()
                    if (expected == null && !backgroundAllowed(client.supportsBackground(), permissions)) {
                        return@withLock null
                    }
                    if (trigger == Trigger.OPEN && syncTypes.keys.none { it in permissions }) return@withLock null

                    suspend fun send(batch: Batch): UploadResult {
                        currentCoroutineContext().ensureActive()
                        if (!canReplay(batch, client.permissionController.getGrantedPermissions())) throw PermissionChanged()
                        val result = SyncApi(owner.address).upload(batch, store.authenticatedOwner(owner)) {
                            store.saveLogin(owner, it)
                        }
                        store.confirm(owner, result)
                        val outcome = when {
                            result.results.any { it.code == "REVISION_CONFLICT" } -> "部分失败 · 版本冲突"
                            result.results.none { it.status == "APPLIED" } -> "失败 · 无可应用数据"
                            result.results.any { it.code == "READ_FAILED" } -> "部分失败 · 读取异常"
                            else -> "成功"
                        }
                        store.record(owner, outcome)
                        return result
                    }

                    if (trigger == Trigger.REPLAY) return@withLock send(pending.items.first { it.id == id })
                    var last: UploadResult? = null
                    var conflict = false
                    for (original in pending.items) {
                        if (!canReplay(original, permissions)) continue
                        try {
                            last = send(original)
                            conflict = conflict || last.results.any { it.code == "REVISION_CONFLICT" }
                        } catch (e: java.io.IOException) {
                            if (!fresh || e is LoginRequired) throw e
                            // Still capture this period's data if the server is offline.
                            break
                        }
                    }
                    if (!fresh && !conflict) {
                        if (last == null) throw PermissionChanged()
                        return@withLock last
                    }
                    val batch = buildBatch(client.readSyncDays(), store.deviceId) { store.revision(owner, it) }
                    currentCoroutineContext().ensureActive()
                    store.keep(owner, batch)
                    retryWhenConnected(batch.id)
                    send(batch)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    store.record(owner, when (e) {
                        is LoginRequired -> "失败 · 需重新登录"
                        is PermissionChanged -> "失败 · 请恢复原批次权限或放弃该批次"
                        is HttpFailure -> "失败 · HTTP ${e.status}"
                        else -> "失败 · 请检查网络、权限与存储"
                    })
                    throw e
                }
            }
        }
}

class HealthSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("batch")
        return try {
            HealthSync(applicationContext).run(if (id == null) Trigger.PERIODIC else Trigger.NETWORK, id = id)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (_: PermissionChanged) {
            Result.success()
        } catch (_: LoginRequired) {
            Result.success()
        } catch (_: Exception) {
            if (id == null) Result.success() else Result.retry()
        }
    }
}
