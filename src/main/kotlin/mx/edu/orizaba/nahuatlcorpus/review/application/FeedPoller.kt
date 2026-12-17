package mx.edu.orizaba.nahuatlcorpus.review.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import mx.edu.orizaba.nahuatlcorpus.review.ports.*

class FeedPoller(
    private val client: FeedClient,
    private val projection: FeedProjection,
    private val transactions: Transactions,
    private val clock: Clock,
    private val executor: Executor,
    private val failed: () -> Unit,
) {
    private val events = ContributionEvents(projection)
    private val guard = Any()
    private var inFlight: Future<*>? = null
    private var lastSuccess: Instant? = null

    fun poll() = await(start(force = true), timeoutMs = null)
    fun catchUpIfStale() = await(start(force = false), timeoutMs = 2_000)

    private fun start(force: Boolean): Future<*>? = synchronized(guard) {
        if (!force && lastSuccess?.let { Duration.between(it, clock.instant()) <= Duration.ofSeconds(1) } == true) {
            return@synchronized null
        }
        inFlight?.takeUnless { it.isDone } ?: FutureTask<Unit> {
            try {
                readPage()
                synchronized(guard) { lastSuccess = clock.instant() }
            } catch (_: Exception) {
                failed()
            }
        }.also {
            executor.execute(it)
            inFlight = it
        }
    }

    private fun await(task: Future<*>?, timeoutMs: Long?) {
        if (task == null) return
        try {
            if (timeoutMs == null) task.get() else task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // The shared poll continues for other callers and the scheduler.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: java.util.concurrent.ExecutionException) {
            // Poll failures must not affect API requests.
        } catch (_: java.util.concurrent.CancellationException) {
            // The executor was stopped while waiting.
        }
    }

    private fun readPage() {
        val after = projection.cursor()
        val page = client.read(after, 200)
        var previous = after
        for (event in page.events) {
            require(event.seq > previous)
            previous = event.seq
        }
        require(previous == page.lastSeq)
        transactions.run {
            // Serialize the commit across replicas as well as calls in this process.
            if (projection.cursor(lock = true) != after) return@run
            for (event in page.events) {
                events.apply(ContributionEvent(event.eventId, event.type, event.version, event.occurredAt, event.data))
            }
            if (page.lastSeq != after) projection.advance(page.lastSeq)
        }
    }
}
