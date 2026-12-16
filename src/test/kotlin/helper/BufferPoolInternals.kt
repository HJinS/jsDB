package helper

import storageEngine.BufferPoolManager
import java.util.concurrent.locks.ReentrantLock

/**
 * [BufferPoolManager]'s private `globalLatch`, read by reflection. Tests use it to hold the pool still at one exact
 * point (it's reentrant, so the test thread can keep using the pool meanwhile) and to see whether another thread is
 * queued on it. Works on a mockk `spyk` too: the spy carries the same field values.
 */
fun BufferPoolManager.globalLatchForTest(): ReentrantLock = privateField("globalLatch")

/** The frame [pageId] is cached in right now (`pageTable[pageId]`), or null if it isn't cached. */
fun BufferPoolManager.cachedFrameIdForTest(pageId: Long): Int? {
    val latch = globalLatchForTest()
    latch.lock()
    try {
        return privateField<Map<Long, Int>>("pageTable")[pageId]
    } finally {
        latch.unlock()
    }
}

private inline fun <reified T> BufferPoolManager.privateField(name: String): T {
    val field = BufferPoolManager::class.java.getDeclaredField(name).apply { isAccessible = true }
    return field.get(this) as T
}
