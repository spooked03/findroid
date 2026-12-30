package dev.jdtech.jellyfin.player.local.mpv

import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import timber.log.Timber

/**
 * Runs the libmpv calls [MPVPlayer] makes on a thread of their own, in order. libmpv calls wait for
 * mpv's core, so a call on the main thread blocks it — into an ANR when the core is stuck (a wedged
 * decoder, a dead connection). Here the main thread only hands the call over: [post] is
 * fire-and-forget, [read] waits a bounded time for a value, [runBounded] waits a bounded time for a
 * call that must finish (the surface going away), [close] runs one last call (`destroy`) and takes
 * no more. A call that throws is logged and dropped.
 */
internal class MpvCallQueue(name: String = "mpv-calls") {
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, name).apply { isDaemon = true }
    }

    private val submitLock = Any()

    @Volatile private var closed = false

    /**
     * A wait for the mpv thread ran out, and it has finished nothing since (as far as this thread
     * saw). Further waits return at once then, so a stuck mpv costs the main thread one timeout,
     * not one per call.
     */
    private val stuckLock = Any()

    @Volatile private var stuck = false

    /**
     * Logs [label] and runs [block] on the mpv thread after every call posted before it. Returns at
     * once.
     */
    fun post(label: String, block: () -> Unit) {
        if (closed) return
        Timber.v(label)
        synchronized(submitLock) {
            if (closed) return
            try {
                executor.execute {
                    try {
                        runLogged(label, block)
                    } finally {
                        if (stuck) {
                            synchronized(stuckLock) { stuck = false }
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                // close() raced this call: mpv is gone.
            }
        }
    }

    /**
     * Logs [label], runs [block] on the mpv thread and waits up to [timeoutMs] for its result. Null
     * when it takes longer, when it fails or after [close]. When [skipIfStuck] is true, returns
     * immediately if mpv is already stuck and skips executing [block] if the wait times out before
     * it starts.
     */
    fun <T> read(
        label: String,
        timeoutMs: Long = READ_TIMEOUT_MS,
        skipIfStuck: Boolean = true,
        block: () -> T?,
    ): T? {
        if (closed || (skipIfStuck && stuck)) return null
        Timber.v(label)
        val task = ReadTask(label, skipIfTimedOut = skipIfStuck, block = block)
        synchronized(submitLock) {
            if (closed || (skipIfStuck && stuck)) return null
            try {
                executor.execute(task)
            } catch (_: RejectedExecutionException) {
                return null
            }
        }
        return try {
            if (task.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                task.result
            } else {
                var shouldWarn = false
                val value =
                    synchronized(stuckLock) {
                        if (task.finished) {
                            task.result
                        } else {
                            task.timedOut = true
                            if (!stuck) {
                                stuck = true
                                shouldWarn = true
                            }
                            null
                        }
                    }
                if (shouldWarn) {
                    Timber.w("$label did not answer within $timeoutMs ms")
                }
                value
            }
        } catch (e: InterruptedException) {
            task.timedOut = true
            Thread.currentThread().interrupt()
            Timber.w(e, "$label interrupted")
            null
        }
    }

    /**
     * Runs [block] on the mpv thread and waits up to [timeoutMs] for it. Returns whether it was
     * done in time; if not, it still runs when mpv gets to it.
     */
    fun runBounded(timeoutMs: Long, block: () -> Unit): Boolean =
        read("drain", timeoutMs, skipIfStuck = false) {
            block()
            true
        } == true

    /**
     * Runs [last] after every call posted before it, then stops the thread. Returns at once, and
     * every call made after it is ignored.
     */
    fun close(last: () -> Unit) {
        if (closed) return
        synchronized(submitLock) {
            if (closed) return
            closed = true
            try {
                executor.execute { runLogged("close", last) }
            } catch (_: RejectedExecutionException) {
                // Already shut down.
            }
            executor.shutdown()
        }
    }

    private fun <T> runLogged(label: String, block: () -> T?): T? =
        try {
            block()
        } catch (e: Exception) {
            Timber.w(e, "mpv call failed: $label")
            null
        }

    private inner class ReadTask<T>(
        private val label: String,
        private val skipIfTimedOut: Boolean,
        private val block: () -> T?,
    ) : CountDownLatch(1), Runnable {
        @Volatile var timedOut = false
        var finished = false
        var result: T? = null
            private set

        override fun run() {
            try {
                if (!skipIfTimedOut || !timedOut) {
                    result = runLogged(label, block)
                }
            } finally {
                synchronized(stuckLock) {
                    finished = true
                    if (stuck) stuck = false
                }
                countDown()
            }
        }
    }

    companion object {
        /** How long the main thread waits for a property. */
        const val READ_TIMEOUT_MS = 1_000L
    }
}
