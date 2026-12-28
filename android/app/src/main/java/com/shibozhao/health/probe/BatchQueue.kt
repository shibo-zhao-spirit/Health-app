package com.shibozhao.health.probe

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

private const val MAX_PENDING = 3

// Whole file is encrypted once. Length prefixes preserve the exact UTF-8 payloads.
class BatchQueue(val items: List<Batch> = emptyList()) {
    fun append(batch: Batch, dropped: (String) -> Unit): BatchQueue {
        if (items.size == MAX_PENDING) dropped(items.first().id)
        return BatchQueue((items + batch).takeLast(MAX_PENDING))
    }

    fun remove(id: String) = BatchQueue(items.filterNot { it.id == id })

    fun encode(): ByteArray {
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).use { out ->
            out.writeInt(items.size)
            items.forEach {
                out.writeInt(it.bytes.size)
                out.write(it.bytes)
            }
        }
        return buffer.toByteArray()
    }

    companion object {
        fun decode(bytes: ByteArray): BatchQueue {
            // M2.5 stored a single raw JSON document with the same key and AAD.
            if (bytes.first() == '{'.code.toByte()) return BatchQueue(listOf(restoreBatch(bytes)))
            val input = java.io.DataInputStream(bytes.inputStream())
            val count = input.readInt().also { require(it in 0..MAX_PENDING) }
            val items = List(count) {
                val size = input.readInt().also { require(it in 1..input.available()) }
                restoreBatch(ByteArray(size).also(input::readFully))
            }
            require(input.available() == 0)
            return BatchQueue(items)
        }
    }
}

data class SyncStatus(
    val time: Long = 0, val outcome: String = "", val pending: List<String> = emptyList(),
    val dropped: Int = 0,
)

fun dueOnOpen(now: Long, last: Long) = last == 0L || now < last || now - last > 3_600_000L

fun backgroundAllowed(supported: Boolean, granted: Set<String>) =
    supported && BACKGROUND_READ in granted && syncTypes.keys.any { it in granted }
