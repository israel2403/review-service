package mx.edu.orizaba.nahuatlcorpus.review.application

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mx.edu.orizaba.nahuatlcorpus.review.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.review.domain.Take
import mx.edu.orizaba.nahuatlcorpus.review.ports.*
import mx.edu.orizaba.nahuatlcorpus.shared.domain.ContributionKind
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TakeStyle
import mx.edu.orizaba.nahuatlcorpus.shared.domain.TranslationState

class FeedPoller(
    private val client: FeedClient,
    private val projection: FeedProjection,
    private val transactions: Transactions,
    private val clock: Clock,
    private val executor: Executor,
    private val failed: () -> Unit,
) {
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
                if (projection.markProcessed(UUID.fromString(event.eventId))) apply(event)
            }
            if (page.lastSeq != after) projection.advance(page.lastSeq)
        }
    }

    private fun apply(event: FeedEvent) {
        when (event.type) {
            "ContributionAnnounced" -> {
                require(event.version == 1)
                val value = json.decodeFromJsonElement(Announced.serializer(), event.data)
                projection.announce(value.contribution(), Instant.parse(event.occurredAt))
            }
            "TakeStored" -> {
                require(event.version == 1)
                val value = json.decodeFromJsonElement(Stored.serializer(), event.data)
                projection.storeTake(UUID.fromString(value.contributionId), value.take())
            }
            "ContributionSubmitted" -> {
                require(event.version == 1)
                val value = json.decodeFromJsonElement(Submitted.serializer(), event.data)
                projection.submit(UUID.fromString(value.contributionId), Instant.parse(value.submittedAt))
            }
            "ContributionDeleted" -> {
                require(event.version == 1)
                val value = json.decodeFromJsonElement(Deleted.serializer(), event.data)
                projection.delete(UUID.fromString(value.contributionId))
            }
        }
    }

    private companion object { val json = Json { ignoreUnknownKeys = true } }
}

@Serializable
private data class Announced(
    val id: String, val publicCode: Long, val contributorId: String, val contributorName: String?,
    val kind: ContributionKind, val nahuatlText: String, val spanishText: String?,
    val translationState: TranslationState, val knownWord: String?, val knownWordMeaning: String?,
    val categoryCode: String, val variantCode: String, val notes: String?, val recordedAt: String?, val createdAt: String,
) {
    fun contribution() = Contribution(
        UUID.fromString(id), publicCode, UUID.fromString(contributorId), contributorName, kind, nahuatlText, spanishText,
        translationState, knownWord, knownWordMeaning, categoryCode, variantCode, notes, recordedAt?.let(Instant::parse),
        Instant.parse(createdAt),
    )
}

@Serializable
private data class Stored(
    val contributionId: String, val number: Int, val style: TakeStyle, val durationMs: Long,
    val peakDbfs: Double, val clipped: Boolean, val uploadedAt: String,
) {
    fun take() = Take(number, style, durationMs, peakDbfs, clipped, Instant.parse(uploadedAt))
}

@Serializable
private data class Submitted(val contributionId: String, val submittedAt: String)

@Serializable
private data class Deleted(val contributionId: String)
