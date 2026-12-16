package helper

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Runs [block] on its own thread, so a test can tell "still waiting" apart from "already returned or threw" (#106).
 *
 * A plain [Thread], not a pool: a pool thread that has finished its task parks waiting for the next one, which would
 * look exactly like a thread that is still waiting inside [block].
 */
class Background<T>(name: String, block: () -> T) {
    private val result = CompletableFuture<T>()
    private val thread = Thread({
        try {
            result.complete(block())
        } catch (e: Throwable) {
            result.completeExceptionally(e)
        }
    }, name).apply { isDaemon = true }

    init {
        thread.start()
    }

    /**
     * Returns once the thread has finished, or is parked somewhere other than [lock]'s own queue - e.g. on a
     * `Condition` of [lock]. No sleeps: it only reads the thread's state, so it can't pass "by timing".
     *
     * A thread blocked in `lock.lock()` is parked too ([Thread.State.WAITING]), which is why [lock]'s queue is excluded:
     * right after another thread lets go of [lock], the thread is still queued there and hasn't decided anything yet.
     */
    fun awaitParkedOutside(lock: ReentrantLock, timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (true) {
            val state = thread.state
            if (state == Thread.State.TERMINATED) return
            val parked = state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING
            if (parked && !lock.hasQueuedThread(thread)) return
            if (System.nanoTime() > deadline) {
                throw AssertionError(
                    "${thread.name} neither finished nor parked within ${timeoutMillis}ms (state $state)",
                )
            }
            Thread.onSpinWait()
        }
    }

    /** Fails - with what [block] returned or threw - unless it is still running. */
    fun shouldStillBeWaiting(what: String) {
        if (!result.isDone) return
        val outcome = runCatching { result.get() }
        throw AssertionError(
            "$what: expected it to still be waiting, but it already " +
                outcome.fold({ "returned $it" }, { "threw ${it.cause ?: it}" }),
            outcome.exceptionOrNull()?.cause,
        )
    }

    /** Waits for [block] to finish and returns its value, or rethrows what it threw. */
    fun await(timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS): T = try {
        result.get(timeoutMillis, TimeUnit.MILLISECONDS)
    } catch (e: java.util.concurrent.ExecutionException) {
        throw e.cause ?: e
    }

    /** Like [await], but hands back the outcome instead of throwing. */
    fun awaitResult(timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS): Result<T> = runCatching { await(timeoutMillis) }

    private companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 10_000L
    }
}
