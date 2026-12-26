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

// Called on the IO dispatcher. Secrets and pending request bodies never enter preferences.
class SyncStore(context: Context) {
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
            pending.delete()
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

    fun forgetLogin() = session.delete()
    fun discard() = pending.delete()

    fun keepTraining(account: Account, draft: TrainingDraft) =
        training.writeEncrypted("training:" + account.namespace, draft.toJson().toString().toByteArray())

    fun pendingTraining(account: Account): TrainingDraft? =
        training.decrypt("training:" + account.namespace)?.let { parseTrainingDraft(JSONObject(it.toString(Charsets.UTF_8))) }

    fun discardTraining() = training.delete()

    fun keep(account: Account, batch: Batch) =
        pending.writeEncrypted("batch:" + account.namespace, batch.bytes)

    fun retry(account: Account): Batch? =
        pending.decrypt("batch:" + account.namespace)?.let(::restoreBatch)

    private fun revisionKey(account: Account, key: ScopeKey) =
        "revision:${account.namespace}:${key.date}:${key.metric}"

    fun revision(account: Account, key: ScopeKey) = prefs.getLong(revisionKey(account, key), 0L)

    fun confirm(account: Account, result: UploadResult) {
        val edit = prefs.edit()
        for (scope in result.results) {
            edit.putLong(revisionKey(account, scope.key), scope.revision)
        }
        // A crash before deletion can only replay the exact same batch.
        check(edit.commit())
        discard()
    }
}
