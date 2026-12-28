package com.shibozhao.health.probe

import org.junit.Assert.*
import org.junit.Test

class BatchQueueTest {
    private fun original(id: String) = restoreBatch(
        """{ "batchId":"$id", "source":"$GADGETBRIDGE", "deviceId":"设备", "scopes":[] }""".toByteArray()
    )

    @Test fun dropsOnlyOldestAndConfirmsById() {
        val dropped = mutableListOf<String>()
        var queue = BatchQueue()
        for (i in 1..5) queue = queue.append(original("$i")) { dropped.add(it) }
        assertEquals(listOf("1", "2"), dropped)
        assertEquals(listOf("3", "4", "5"), queue.items.map { it.id })
        assertEquals(listOf("3", "5"), queue.remove("4").items.map { it.id })
    }

    @Test fun decodeLegacyThenReplayWithoutReserializing() {
        val a = original("a")
        val b = original("b")
        val queue = BatchQueue.decode(a.bytes).append(b) { fail() }
        val restored = BatchQueue.decode(queue.encode())
        listOf(a, b).zip(restored.items).forEach { (before, after) ->
            assertEquals(before.id, after.id)
            assertArrayEquals(before.bytes, after.bytes)
        }
        assertThrows(IllegalArgumentException::class.java) { BatchQueue.decode(queue.encode().dropLast(1).toByteArray()) }
    }

    @Test fun firstOpenAndStrictHourBoundary() {
        assertTrue(dueOnOpen(50, 0))
        assertFalse(dueOnOpen(3_600_010, 10))
        assertTrue(dueOnOpen(3_600_011, 10))
        assertTrue(dueOnOpen(10, 11))
    }

    @Test fun backgroundNeedsFeatureAndBothKindsOfGrant() {
        val permissions = syncTypes.keys + BACKGROUND_READ
        assertTrue(backgroundAllowed(true, permissions))
        assertFalse(backgroundAllowed(false, permissions))
        assertFalse(backgroundAllowed(true, syncTypes.keys))
        assertFalse(backgroundAllowed(true, setOf(BACKGROUND_READ)))
    }
}
