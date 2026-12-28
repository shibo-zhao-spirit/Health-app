package com.shibozhao.health.probe

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex

// Workers and all foreground API calls share the same rotating refresh token.
internal val sessionLock = Mutex()
internal val syncStatus = MutableStateFlow(SyncStatus())

// Called on the IO dispatcher. Secrets and pending request bodies never enter preferences.
class SyncStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("manual-sync", Context.MODE_PRIVATE)
    private val session = AtomicFile(File(context.noBackupFilesDir, "session.bin"))
    private val pending = AtomicFile(File(context.noBackupFilesDir, "manual-batch.bin"))
    private val training = AtomicFile(File(context.noBackupFilesDir, "training-pending.bin"))

    private val key: SecretKey by lazy {
        val alias = "health.manual-sync.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        ).apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }

    private fun AtomicFile.writeEncrypted(aad: String, bytes: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad.toByteArray())
        check(cipher.iv.size == 12)
        val out = startWrite()
        try {
            out.write(cipher.iv)
            out.write(cipher.doFinal(bytes))
            finishWrite(out)
        } catch (e: Exception) {
            failWrite(out)
            throw e
        }
    }

    private fun AtomicFile.decrypt(aad: String): ByteArray? {
        val data = try { readFully() } catch (_: FileNotFoundException) { return null }
        require(data.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        cipher.updateAAD(aad.toByteArray())
        return cipher.doFinal(data, 12, data.size - 12)
    }

    val address get() = prefs.getString("address", "").orEmpty()
    fun saveAddress(address: String) {
        check(prefs.edit().putString("address", serverAddress(address)).commit())
    }

    val deviceId: String
        get() = prefs.getString("device", null) ?: UUID.randomUUID().toString().also {
            check(prefs.edit().putString("device", it).commit())
        }

    fun saveLogin(account: Account, tokens: Tokens) {
        if (prefs.getString("owner", null) != account.namespace) {
            Reminder(context).resetDay()
            clearSync()
            training.delete()
            check(prefs.edit().putString("owner", account.namespace).commit())
        }
        val obj = JSONObject().put("username", account.username)
            .put("access", tokens.access).put("refresh", tokens.refresh)
        session.writeEncrypted("session:" + account.address, obj.toString().toByteArray())
    }

    fun login(): Pair<Account, Tokens>? {
        val server = address
        val bytes = session.decrypt("session:$server") ?: return null
        val obj = JSONObject(bytes.toString(Charsets.UTF_8))
        val account = Account(serverAddress(server), obj.getString("username"))
        return account to Tokens(obj.getString("access"), obj.getString("refresh"))
    }

    fun forgetLogin() {
        session.delete()
        Reminder(context).cancel()
    }
    fun clearSync() {
        pending.delete()
        check(prefs.edit().remove("attempt").remove("outcome").remove("dropped").commit())
        syncStatus.value = SyncStatus()
    }

    fun authenticatedOwner(owner: Account): Tokens {
        val (current, pair) = login() ?: throw LoginRequired()
        if (current != owner) throw LoginRequired()
        return pair
    }

    fun publish(account: Account, batches: BatchQueue = queue(account)) {
        syncStatus.value = SyncStatus(prefs.getLong("attempt", 0), prefs.getString("outcome", "").orEmpty(),
            batches.items.map { it.id }, prefs.getInt("dropped", 0))
    }

    fun record(account: Account, outcome: String) {
        check(prefs.edit().putLong("attempt", System.currentTimeMillis()).putString("outcome", outcome).commit())
        publish(account)
    }

    fun keepTraining(account: Account, draft: TrainingDraft) =
        training.writeEncrypted("training:" + account.namespace, draft.toJson().toString().toByteArray())

    fun pendingTraining(account: Account): TrainingDraft? =
        training.decrypt("training:" + account.namespace)?.let { parseTrainingDraft(JSONObject(it.toString(Charsets.UTF_8))) }

    fun discardTraining() = training.delete()

    fun queue(account: Account) =
        pending.decrypt("batch:" + account.namespace)?.let(BatchQueue::decode) ?: BatchQueue()

    fun keep(account: Account, batch: Batch) {
        val next = queue(account).append(batch) {
            check(prefs.edit().putInt("dropped", prefs.getInt("dropped", 0) + 1).commit())
            android.util.Log.w("HealthSync", "队列超限，已丢弃最旧批次 $it")
        }
        writeQueue(account, next)
    }

    fun discard(account: Account, id: String) = writeQueue(account, queue(account).remove(id))

    private fun writeQueue(account: Account, next: BatchQueue) {
        if (next.items.isEmpty()) pending.delete()
        else pending.writeEncrypted("batch:" + account.namespace, next.encode())
        publish(account, next)
    }

    private fun revisionKey(account: Account, key: ScopeKey) =
        "revision:${account.namespace}:${key.date}:${key.metric}"

    fun revision(account: Account, key: ScopeKey) = prefs.getLong(revisionKey(account, key), 0L)

    fun confirm(account: Account, result: UploadResult) {
        val edit = prefs.edit()
        for (scope in result.results) {
            edit.putLong(revisionKey(account, scope.key), maxOf(revision(account, scope.key), scope.revision))
        }
        // A crash before deletion can only replay the exact same batch.
        check(edit.commit())
        discard(account, result.batchId)
    }
}
