package mx.edu.orizaba.nahuatlcorpus.review.application

import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mx.edu.orizaba.nahuatlcorpus.review.domain.Contribution
import mx.edu.orizaba.nahuatlcorpus.review.domain.SentState
import mx.edu.orizaba.nahuatlcorpus.review.domain.Take
import mx.edu.orizaba.nahuatlcorpus.review.observability.REQUEST_ID_MDC
import mx.edu.orizaba.nahuatlcorpus.review.observability.withRequestId
import mx.edu.orizaba.nahuatlcorpus.review.observability.withRequestIds
import mx.edu.orizaba.nahuatlcorpus.review.ports.*
import org.slf4j.MDC

class FeedPollerTest {
    @Test
    fun propagatesCallerIdToFeedWorkerAndClearsItAfterPolling() {
        val repo = MemoryProjection()
        val observed = mutableListOf<String?>()
        Executors.newSingleThreadExecutor().use { executor ->
            val poller = FeedPoller(FeedClient { after, _ ->
                observed.add(MDC.get(REQUEST_ID_MDC))
                FeedPage(emptyList(), after)
            }, repo, repo, Clock.systemUTC(), executor.withRequestIds()) { error("Unexpected poll failure") }
            withRequestId("abc12345-feed") { poller.catchUpIfStale() }
            poller.poll()
            assertEquals("abc12345-feed", observed.first())
            val scheduled = assertNotNull(observed.last())
            assertEquals(scheduled, UUID.fromString(scheduled).toString())
            assertNull(executor.submit<String?> { MDC.get(REQUEST_ID_MDC) }.get())
        }
    }

    @Test
    fun appliesPagesOnceAndRollsBackTheWholePageOnFailure() {
        val repo = MemoryProjection()
        val id = UUID.randomUUID()
        val time = Instant.EPOCH.toString()
        fun event(seq: Long, type: String, data: kotlinx.serialization.json.JsonObject) =
            FeedEvent(seq, UUID.randomUUID().toString(), type, 1, time, data)
        val announcement = event(1, "ContributionAnnounced", buildJsonObject {
            put("id", id.toString()); put("publicCode", 1); put("contributorId", UUID.randomUUID().toString())
            put("contributorName", "Ana"); put("kind", "WORD"); put("nahuatlText", "Ātl"); put("spanishText", "Agua")
            put("translationState", "COMPLETE"); put("knownWord", null as String?); put("knownWordMeaning", null as String?)
            put("categoryCode", "naturaleza"); put("variantCode", "zongolica-ver"); put("notes", null as String?)
            put("recordedAt", null as String?); put("createdAt", time)
        })
        val upload = event(2, "TakeStored", buildJsonObject {
            put("contributionId", id.toString()); put("number", 1); put("style", "NORMAL")
            put("durationMs", 400); put("peakDbfs", -10.0); put("clipped", false); put("uploadedAt", time)
        })
        val submission = event(3, "ContributionSubmitted", buildJsonObject {
            put("contributionId", id.toString()); put("submittedAt", time)
        })
        val unknown = event(4, "FutureEvent", buildJsonObject {})
        val deleted = event(6, "ContributionDeleted", buildJsonObject { put("contributionId", id.toString()) })
        var page = FeedPage(listOf(announcement, upload), 2)
        var failFetch = false
        var warnings = 0
        Executors.newSingleThreadExecutor().use { executor ->
            val poller = FeedPoller(FeedClient { after, limit ->
                assertEquals(repo.seq, after)
                assertEquals(200, limit)
                check(!failFetch)
                page
            }, repo, repo, Clock.systemUTC(), executor) { warnings++ }

            repo.rejectCommit = true
            poller.poll()
            assertEquals(0L, repo.seq)
            assertTrue(repo.events.isEmpty())
            assertTrue(repo.records.isEmpty())
            assertEquals(1, warnings)

            repo.rejectCommit = false
            poller.poll()
            assertEquals(2L, repo.seq)
            assertEquals(SentState.NOT_SENT, repo.records[id]?.sentState)
            assertEquals(1, repo.takes.size)

            page = FeedPage(listOf(submission, unknown, announcement.copy(seq = 5)), 5)
            poller.poll()
            assertEquals(5L, repo.seq)
            assertEquals(SentState.SENT, repo.records[id]?.sentState)
            assertEquals(4, repo.events.size)

            page = FeedPage(listOf(deleted), 6)
            failFetch = true
            poller.poll()
            assertEquals(5L, repo.seq)
            assertEquals(2, warnings)
            failFetch = false
            poller.poll()
            assertEquals(6L, repo.seq)
            assertFalse(repo.records.values.any { it.sentState != SentState.DELETED })
        }
    }

    @Test
    fun aRefreshSharesTheScheduledPollAndStopsWaitingAfterTwoSeconds() {
        val readStarted = CountDownLatch(1)
        val allowResponse = CountDownLatch(1)
        val calls = AtomicInteger()
        val repo = MemoryProjection()
        Executors.newSingleThreadExecutor().use { pollThread ->
            Executors.newSingleThreadExecutor().use { scheduler ->
                val poller = FeedPoller(FeedClient { after, _ ->
                    calls.incrementAndGet()
                    readStarted.countDown()
                    check(allowResponse.await(10, TimeUnit.SECONDS))
                    FeedPage(emptyList(), after)
                }, repo, repo, Clock.systemUTC(), pollThread) { error("Unexpected poll failure") }
                val scheduled = scheduler.submit { poller.poll() }
                try {
                    assertTrue(readStarted.await(5, TimeUnit.SECONDS))
                    poller.catchUpIfStale()
                    assertFalse(scheduled.isDone)
                    assertEquals(1, calls.get())
                } finally {
                    allowResponse.countDown()
                }
                scheduled.get(5, TimeUnit.SECONDS)
                poller.catchUpIfStale()
                assertEquals(1, calls.get())
            }
        }
    }

    private class MemoryProjection : FeedProjection, Transactions {
        var seq = 0L
        var rejectCommit = false
        val events = mutableSetOf<UUID>()
        val records = mutableMapOf<UUID, Contribution>()
        val takes = mutableMapOf<Pair<UUID, Int>, Take>()
        override fun cursor(lock: Boolean) = seq
        override fun advance(seq: Long) { this.seq = seq }
        override fun markProcessed(event: UUID) = events.add(event)
        override fun announce(contribution: Contribution, occurredAt: Instant) { records[contribution.id] = contribution }
        override fun storeTake(id: UUID, take: Take) { takes[id to take.number] = take }
        override fun submit(id: UUID, at: Instant) {
            records[id] = records.getValue(id).copy(sentState = SentState.SENT, submittedAt = at)
        }
        override fun delete(id: UUID) { records[id] = records.getValue(id).copy(sentState = SentState.DELETED) }

        override fun <T : Any> run(block: () -> T): T {
            val before = seq
            val oldEvents = events.toSet()
            val oldRecords = records.toMap()
            val oldTakes = takes.toMap()
            try {
                val result = block()
                check(!rejectCommit)
                return result
            } catch (failure: Exception) {
                seq = before
                events.clear(); events.addAll(oldEvents)
                records.clear(); records.putAll(oldRecords)
                takes.clear(); takes.putAll(oldTakes)
                throw failure
            }
        }
    }
}
